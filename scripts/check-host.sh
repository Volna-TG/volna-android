#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
runs=${1:-1}
[[ "$runs" =~ ^[1-9][0-9]*$ ]] || exit 2
out=${VOLNA_HOST_OUT:-"$PWD/build/host-tests"}
mkdir -p "$out"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-"$out/target"}"
cargo test --locked --release --manifest-path native-core/Cargo.toml
cargo build --locked --release --manifest-path native-core/Cargo.toml
javac -d "$out" app/src/main/java/app/volna/{NativeCrypto,RawWebSocket,Dns,LocalProxy,SocksRequest,ListenerPort,TelegramProbe,TgWebMsgSplitter,RouteOptions,RouteDialer,RouteTraffic,TgWebEngine}.java tests/*.java benchmarks/*.java
for suite in DnsTest FramingTest LocalProxyTest NativeCryptoTest RawWebSocketTest TelegramProbeTest StandardRouteTest RouteDialerTest RouteTrafficTest StandardStress; do
    timeout 60 java -Xcheck:jni -Xmx96m -Djava.library.path="$CARGO_TARGET_DIR/release" -cp "$out" "app.volna.$suite"
    echo "PASS $suite"
done
"${PYTHON:-python3}" -B tests/test_release_tool.py -v
for ((i=0; i<runs; i++)); do
    timeout 150 java -Xcheck:jni -Xmx32m -Djava.library.path="$CARGO_TARGET_DIR/release" -cp "$out" app.volna.VolnaStress
done
if [[ "${BENCHMARKS:-0}" == 1 ]]; then
    for bench in AllocationBench StreamAllocationBench HandshakeBench AuditBench SocksBench UploadBench; do
        java -Xmx96m -Djava.library.path="$CARGO_TARGET_DIR/release" -cp "$out" "app.volna.$bench"
    done
fi
