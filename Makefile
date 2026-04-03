.PHONY: build server controller apk-debug apk-release docker-build docker-run

# ── Build ────────────────────────────────────────────────────────────
build:
	cargo build --release

server:
	cargo run -p letme-server

controller:
	cargo run -p letme-ctl -- $(ARGS)

# ── Android ──────────────────────────────────────────────────────────
apk-debug:
	cd android && ./gradlew assembleDebug

apk-release:
	cd android && ./gradlew assembleRelease

# ── Docker (server) ──────────────────────────────────────────────────
docker-build:
	docker build -t letme-server .

docker-run:
	docker run -d --name letme-server -p 9900:9900 letme-server
