use std::io::Write as _;
use std::time::{SystemTime, UNIX_EPOCH};

use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio_tungstenite::connect_async;
use tokio_tungstenite::tungstenite::Message;

const HELP: &str = r#"
Commands:
  vol <0-100>     Set volume
  vol+ / vol-     Volume up / down
  mute            Toggle mute
  bright <0-100>  Set brightness
  bright+ / -     Brightness up / down
  screenoff       Lock screen
  screenshot      Capture screenshot
  pause / play    Media control
  status          Phone status
  help            Show this help
  quit            Exit
"#;

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();

    let server = std::env::var("LETME_SERVER")
        .ok()
        .or_else(|| args.first().cloned())
        .unwrap_or_else(|| {
            eprintln!("Usage: letme-ctl <server_url> <token>");
            eprintln!("  Or set LETME_SERVER and LETME_TOKEN env vars");
            std::process::exit(1);
        });

    let token = std::env::var("LETME_TOKEN")
        .ok()
        .or_else(|| args.get(1).cloned())
        .unwrap_or_else(|| {
            eprintln!("Missing token");
            std::process::exit(1);
        });

    eprintln!("Connecting to {server} ...");

    let (ws, _) = connect_async(&server).await.expect("connect failed");
    let (mut sink, mut stream) = ws.split();

    // ── Auth ────────────────────────────────────────────────────────
    sink.send(Message::Text(
        json!({"type":"auth","token":token,"role":"controller"}).to_string(),
    ))
    .await
    .expect("send auth failed");

    match stream.next().await {
        Some(Ok(Message::Text(text))) => {
            let v: Value = serde_json::from_str(&text).expect("bad auth response");
            if v["type"].as_str() != Some("auth_ok") {
                eprintln!("Auth failed: {v}");
                std::process::exit(1);
            }
            let phone = if v["phone_online"].as_bool() == Some(true) {
                "online"
            } else {
                "offline"
            };
            println!("Connected. Phone: {phone}");
        }
        other => {
            eprintln!("Unexpected auth response: {other:?}");
            std::process::exit(1);
        }
    }

    println!("{HELP}");

    // ── Recv task ───────────────────────────────────────────────────
    let recv = tokio::spawn(async move {
        while let Some(Ok(msg)) = stream.next().await {
            if let Message::Text(text) = msg {
                handle_response(&text);
                prompt();
            }
        }
        eprintln!("\nConnection lost.");
    });

    // ── Stdin loop ──────────────────────────────────────────────────
    let stdin = BufReader::new(tokio::io::stdin());
    let mut lines = stdin.lines();

    prompt();

    while let Ok(Some(line)) = lines.next_line().await {
        let line = line.trim().to_string();
        if line.is_empty() {
            prompt();
            continue;
        }

        let parts: Vec<&str> = line.split_whitespace().collect();
        let cmd = parts[0].to_lowercase();

        let msg = match cmd.as_str() {
            "quit" | "exit" | "q" => break,
            "help" => {
                println!("{HELP}");
                prompt();
                continue;
            }
            "vol" if parts.len() > 1 => match parts[1].parse::<i32>() {
                Ok(v) => json!({"cmd":"volume_set","value":v}),
                _ => {
                    println!("Invalid value");
                    prompt();
                    continue;
                }
            },
            "vol+" => json!({"cmd":"volume_up"}),
            "vol-" => json!({"cmd":"volume_down"}),
            "mute" => json!({"cmd":"volume_mute"}),
            "bright" if parts.len() > 1 => match parts[1].parse::<i32>() {
                Ok(v) => json!({"cmd":"brightness_set","value":v}),
                _ => {
                    println!("Invalid value");
                    prompt();
                    continue;
                }
            },
            "bright+" => json!({"cmd":"brightness_up"}),
            "bright-" => json!({"cmd":"brightness_down"}),
            "screenoff" => json!({"cmd":"screen_off"}),
            "screenshot" => json!({"cmd":"screenshot"}),
            "pause" => json!({"cmd":"media_pause"}),
            "play" => json!({"cmd":"media_play"}),
            "status" => json!({"cmd":"status"}),
            _ => {
                println!("Unknown: {cmd}. Type 'help'.");
                prompt();
                continue;
            }
        };

        if sink.send(Message::Text(msg.to_string())).await.is_err() {
            eprintln!("Send failed");
            break;
        }
    }

    recv.abort();
}

fn prompt() {
    print!("> ");
    let _ = std::io::stdout().flush();
}

fn handle_response(text: &str) {
    let v: Value = match serde_json::from_str(text) {
        Ok(v) => v,
        Err(_) => {
            println!("\n[raw] {text}");
            return;
        }
    };

    match v["type"].as_str() {
        Some("screenshot") => {
            if let Some(data) = v["data"].as_str() {
                match B64.decode(data) {
                    Ok(bytes) => {
                        let ts = SystemTime::now()
                            .duration_since(UNIX_EPOCH)
                            .unwrap()
                            .as_secs();
                        let name = format!("screenshot_{ts}.jpg");
                        if std::fs::write(&name, &bytes).is_ok() {
                            println!("\n[screenshot] saved: {name} ({}KB)", bytes.len() / 1024);
                        } else {
                            println!("\n[error] failed to save screenshot");
                        }
                    }
                    Err(e) => println!("\n[error] decode: {e}"),
                }
            }
        }
        Some("status") => {
            if let Some(d) = v.get("data") {
                println!(
                    "\n[status] model={} vol={}% bright={}% battery={}% screen={}",
                    d["model"].as_str().unwrap_or("?"),
                    d["volume"].as_i64().unwrap_or(-1),
                    d["brightness"].as_i64().unwrap_or(-1),
                    d["battery"].as_i64().unwrap_or(-1),
                    if d["screen_on"].as_bool() == Some(true) {
                        "on"
                    } else {
                        "off"
                    }
                );
            }
        }
        Some("ack") => {
            println!("\n[ok] {}", v["cmd"].as_str().unwrap_or(""));
        }
        Some("error") => {
            println!("\n[error] {}", v["message"].as_str().unwrap_or(""));
        }
        Some("phone_online") => println!("\n[notice] Phone is now online"),
        Some("phone_offline") => println!("\n[notice] Phone went offline"),
        _ => println!("\n[recv] {v}"),
    }
}
