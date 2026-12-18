#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
old=${1:?Path to 2.7.11 host classes}
new=${2:?Path to current host classes}
base_lib=${3:?2.7.11 library directory}
current_lib=${4:?Current library directory}
out=${5:-"$PWD/build/frames"}
mkdir -p "$out"
sed -e '/TgWebMsgSplitter splitter = new/a\            byte[] plain = new byte[Math.max(256, Integer.highestOneBit(size - 1) << 1)];' \
    -e 's/splitter.transcode(dec, enc, packet, size, output);/NativeCrypto.transcodeBuffer(dec, enc, packet, size, plain); splitter.split(packet, plain, size, output);/' \
    -e 's/splitter.index.length \* Integer.BYTES/plain.length/' benchmarks/FrameBench.java > "$out/FrameBench.java"
javac -cp "$old" -d "$out" "$out/FrameBench.java"
echo "revision,bytes,frames,ns_per_block,java_allocated_per_block,index_or_plain_capacity"
for rev in old new new old old new new old old new; do
    if [[ "$rev" = old ]]; then
        path="$out:$old"
        lib="$base_lib"
    else
        path="$new"
        lib="$current_lib"
    fi
    java -Xmx96m -cp "$path" -Djava.library.path="$lib" app.volna.FrameBench | sed "s/^/$rev,/"
done
