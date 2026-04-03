use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use log::{info, warn};
use serde_json::{json, Value};
use tokio::net::TcpListener;
use tokio::sync::{mpsc, RwLock};
use tokio_tungstenite::accept_async;
use tokio_tungstenite::tungstenite::Message;

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

type Tx = mpsc::UnboundedSender<Message>;
type State = Arc<RwLock<HashMap<String, Room>>>;

struct Room {
    phone: Option<(u64, Tx)>,
    controllers: HashMap<u64, Tx>,
}

impl Room {
    fn new() -> Self {
        Self {
            phone: None,
            controllers: HashMap::new(),
        }
    }

    fn is_empty(&self) -> bool {
        self.phone.is_none() && self.controllers.is_empty()
    }
}

#[tokio::main]
async fn main() {
    env_logger::Builder::from_env(env_logger::Env::default().default_filter_or("info")).init();

    let host = std::env::var("LETME_HOST").unwrap_or_else(|_| "0.0.0.0".into());
    let port = std::env::var("LETME_PORT").unwrap_or_else(|_| "9900".into());
    let addr = format!("{host}:{port}");

    let listener = TcpListener::bind(&addr).await.expect("failed to bind");
    info!("Relay listening on ws://{addr}");

    let state: State = Arc::default();

    while let Ok((stream, addr)) = listener.accept().await {
        tokio::spawn(handle(stream, addr, state.clone()));
    }
}

async fn handle(
    stream: tokio::net::TcpStream,
    addr: std::net::SocketAddr,
    state: State,
) {
    let ws = match accept_async(stream).await {
        Ok(ws) => ws,
        Err(e) => {
            warn!("{addr}: handshake failed: {e}");
            return;
        }
    };

    let (mut sink, mut stream_rx) = ws.split();

    // ── Auth handshake ──────────────────────────────────────────────
    let text = match tokio::time::timeout(Duration::from_secs(10), stream_rx.next()).await {
        Ok(Some(Ok(Message::Text(t)))) => t,
        _ => {
            let _ = sink
                .send(Message::Text(
                    json!({"type":"error","message":"auth timeout"}).to_string(),
                ))
                .await;
            return;
        }
    };

    let auth: Value = match serde_json::from_str(&text) {
        Ok(v) => v,
        _ => {
            let _ = sink
                .send(Message::Text(
                    json!({"type":"error","message":"bad json"}).to_string(),
                ))
                .await;
            return;
        }
    };

    if auth["type"].as_str() != Some("auth") {
        let _ = sink
            .send(Message::Text(
                json!({"type":"error","message":"expected auth"}).to_string(),
            ))
            .await;
        return;
    }

    let token = auth["token"].as_str().unwrap_or("").to_string();
    let role = auth["role"].as_str().unwrap_or("").to_string();

    if token.is_empty() || !matches!(role.as_str(), "phone" | "controller") {
        let _ = sink
            .send(Message::Text(
                json!({"type":"error","message":"bad token/role"}).to_string(),
            ))
            .await;
        return;
    }

    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    let (tx, mut rx) = mpsc::unbounded_channel::<Message>();
    let tag = format!("{}…", &token[..token.len().min(8)]);

    // ── Register in room ────────────────────────────────────────────
    {
        let mut rooms = state.write().await;
        let room = rooms.entry(token.clone()).or_insert_with(Room::new);

        if role == "phone" {
            if room.phone.is_some() {
                let _ = sink
                    .send(Message::Text(
                        json!({"type":"error","message":"phone already connected"}).to_string(),
                    ))
                    .await;
                return;
            }
            room.phone = Some((id, tx.clone()));
            let _ = sink
                .send(Message::Text(
                    json!({"type":"auth_ok","role":"phone"}).to_string(),
                ))
                .await;
            info!("[{tag}] phone connected");

            // Notify controllers
            for (_, c) in &room.controllers {
                let _ = c.send(Message::Text(
                    json!({"type":"phone_online"}).to_string(),
                ));
            }
        } else {
            let online = room.phone.is_some();
            room.controllers.insert(id, tx.clone());
            let _ = sink
                .send(Message::Text(
                    json!({"type":"auth_ok","role":"controller","phone_online":online}).to_string(),
                ))
                .await;
            info!("[{tag}] controller connected");
        }
    }

    // ── Forward channel → WebSocket ─────────────────────────────────
    let fwd = tokio::spawn(async move {
        while let Some(msg) = rx.recv().await {
            if sink.send(msg).await.is_err() {
                break;
            }
        }
    });

    // ── Route incoming messages ─────────────────────────────────────
    while let Some(Ok(msg)) = stream_rx.next().await {
        match &msg {
            Message::Text(_) | Message::Binary(_) => {
                let rooms = state.read().await;
                if let Some(room) = rooms.get(&token) {
                    if role == "controller" {
                        if let Some((_, ptx)) = &room.phone {
                            let _ = ptx.send(msg);
                        } else {
                            let _ = tx.send(Message::Text(
                                json!({"type":"error","message":"phone offline"}).to_string(),
                            ));
                        }
                    } else {
                        for (_, ctx) in &room.controllers {
                            let _ = ctx.send(msg.clone());
                        }
                    }
                }
            }
            Message::Close(_) => break,
            _ => {}
        }
    }

    // ── Cleanup ─────────────────────────────────────────────────────
    {
        let mut rooms = state.write().await;
        if let Some(room) = rooms.get_mut(&token) {
            if role == "phone" {
                room.phone = None;
                info!("[{tag}] phone disconnected");
                for (_, c) in &room.controllers {
                    let _ = c.send(Message::Text(
                        json!({"type":"phone_offline"}).to_string(),
                    ));
                }
            } else {
                room.controllers.remove(&id);
                info!("[{tag}] controller disconnected");
            }
            if room.is_empty() {
                rooms.remove(&token);
            }
        }
    }

    fwd.abort();
}
