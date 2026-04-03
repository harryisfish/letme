FROM rust:1.94-slim AS builder
RUN apt-get update && apt-get install -y --no-install-recommends pkg-config libssl-dev && rm -rf /var/lib/apt/lists/*
WORKDIR /build
COPY Cargo.toml ./
COPY server/ server/
COPY controller/ controller/
RUN cargo build --release -p letme-server

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates && rm -rf /var/lib/apt/lists/*
COPY --from=builder /build/target/release/letme-server /usr/local/bin/
EXPOSE 9900
CMD ["letme-server"]
