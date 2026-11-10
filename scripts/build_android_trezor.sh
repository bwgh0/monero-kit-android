#!/bin/bash
# Build the Monero native static libs for Android and install them into
# monerokit/external-libs. Trezor hardware-wallet support is opt-in
# (TREZOR=ON); the default build (TREZOR=OFF) matches the non-Trezor libs the
# kit shipped before: libdevice_trezor.a is the upstream stub.
#
# Mirrors monero_c_build/build_ios_trezor.sh's verify-then-install discipline:
# nothing is copied into the kit until the built archives prove they are the
# expected wallet2 version and (with TREZOR=ON) contain real device_trezor
# objects and the trezor-enabled wallet API.
#
# Pipeline provenance:
#   - xmrwallet (monerujo) docker build system @ 41a7b7b
#   - monero-project/monero @ v0.18.5.4 (85f036ba, "Fluorine Fermi"),
#     tag object f6f5778d signed by tobtoht (GitHub verification: valid)
#   - + scripts/patches/monero/ (applied in order, all carried on purpose):
#       0001-0003  monerujo delta rebased from m2049r/monero 51eff04e9
#                  (release-v0.18.3.4-monerujo minus upstream v0.18.3.4):
#                  MONERUJO cmake option, Coins/CoinsInfo API, Sidekick
#                  device, m_transfers_mutex, subaddress lookahead 5/20
#       0004       horizontalsystems generateKey/generateAddress statics
#       0005,0007  release-static-android-*-wallet_api-trezor make targets
#       0006       CheckTrezor: link liblog in the protobuf try_compile
#       0008       0.18.4.6+ port of the sidekick chacha_key hex printer
#                  (epee::as_byte_span rejects mlocked<> types)
#       0009       Wallet::abortDaemonRequests() (last virtual) wraps
#                  wallet2::shutdown(): port of monero_c patch 0024
#       0010       WalletImpl::doInit honors use_ssl (verified TLS with
#                  the CA file in MONERO_TLS_CA_FILE, no plain fallback),
#                  epee hostname check for user_ca: port of monero_c
#                  patch 0023. No API or vtable change.
#     m2049r/monero has no 0.18.4.x/0.18.5.x branch (newest is
#     release-v0.18.3.4-monerujo), hence upstream tag + rebased delta.
#     The 0.18.4.6 patches apply to 0.18.5.4 with no content change.
#   - + scripts/patches/xmrwallet/ (protobuf 3.6.1 stage, docker fixes,
#     0007 = TREZOR build arg)
#
# Toolchain inside docker: NDK r17c standalone toolchain, API 21, libc++
# (identical to the original build, so the untouched prebuilt boost 1.70 /
# openssl 3.0.5 / sodium / zmq / unbound archives stay ABI-compatible).
#
# Requirements: docker (with linux/amd64 emulation — Rosetta on Apple Silicon),
# git, ~25 GB free disk. First build takes 1-3 hours (deps built under
# emulation); with the dependency layers cached, ~4 min per ABI.
#
# Usage: [TREZOR=ON] scripts/build_android_trezor.sh [arm64|arm32|x86_64|all]
#   arm64 (default) — arm64-v8a only
#   arm32           — armeabi-v7a only
#   x86_64          — x86_64 only
#   all             — arm64-v8a + armeabi-v7a + x86_64, one docker build each

set -euo pipefail

TARGET="${1:-arm64}"
TREZOR="${TREZOR:-OFF}"
REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
NATIVE_DIR="$REPO_DIR/native-build"
XMR_DIR="$NATIVE_DIR/xmrwallet"
MONERO_DIR="$XMR_DIR/external-libs/monero"
PATCH_DIR="$REPO_DIR/scripts/patches"

XMRWALLET_COMMIT="41a7b7ba6123920ba88145c1fc1ec3a6974b991a"
MONERO_REPO="https://github.com/monero-project/monero.git"
MONERO_TAG="v0.18.5.4"
MONERO_COMMIT="85f036ba7019cd36f08e8a38a27c37ea7b522618"
MONERO_VERSION="0.18.5.4"

die() { echo "FATAL: $*" >&2; exit 1; }

case "$TREZOR" in ON|OFF) ;; *) die "TREZOR must be ON or OFF (got '$TREZOR')" ;; esac

command -v docker >/dev/null || die "docker not found"
docker info >/dev/null 2>&1 || die "docker daemon not running"

# ---------------------------------------------------------------- sources ---
mkdir -p "$NATIVE_DIR"
if [ ! -d "$XMR_DIR/.git" ]; then
    echo "=== Cloning xmrwallet @ $XMRWALLET_COMMIT ==="
    git clone https://github.com/m2049r/xmrwallet.git "$XMR_DIR"
    git -C "$XMR_DIR" checkout "$XMRWALLET_COMMIT"
    for p in "$PATCH_DIR"/xmrwallet/*.patch; do
        echo "--- applying $(basename "$p")"
        git -C "$XMR_DIR" am "$p"
    done
fi
if [ ! -d "$MONERO_DIR/.git" ]; then
    echo "=== Cloning monero-project/monero @ $MONERO_TAG ==="
    git clone --branch "$MONERO_TAG" "$MONERO_REPO" "$MONERO_DIR"
    [ "$(git -C "$MONERO_DIR" rev-parse HEAD)" = "$MONERO_COMMIT" ] \
        || die "$MONERO_TAG does not resolve to $MONERO_COMMIT (tag moved?)"
    git -C "$MONERO_DIR" submodule update --init --recursive
    for p in "$PATCH_DIR"/monero/*.patch; do
        echo "--- applying $(basename "$p")"
        git -C "$MONERO_DIR" am "$p"
    done
fi
# The patch commits sit on top of the pinned tag commit; refuse anything else.
git -C "$MONERO_DIR" merge-base --is-ancestor "$MONERO_COMMIT" HEAD \
    || die "monero source is not based on $MONERO_COMMIT"

case "$TARGET" in
    arm64)  ABIS="arm64-v8a" ;;
    arm32)  ABIS="armeabi-v7a" ;;
    x86_64) ABIS="x86_64" ;;
    all)    ABIS="arm64-v8a armeabi-v7a x86_64" ;;
    *)      die "unknown target '$TARGET' (use arm64|arm32|x86_64|all)" ;;
esac

NPROC="$(sysctl -n hw.ncpu 2>/dev/null || nproc)"
NM="" STRIP=""
command -v llvm-nm >/dev/null && NM="llvm-nm"
for bin in "$HOME/Library/Android/sdk/ndk"/*/toolchains/llvm/prebuilt/*/bin; do
    [ -x "$bin/llvm-nm" ] && NM="${NM:-$bin/llvm-nm}"
    [ -x "$bin/llvm-strip" ] && STRIP="$bin/llvm-strip"
done
# macOS /usr/bin/nm cannot read Android ELF archives; it prints nothing and
# every grep below would fail with a misleading message.
[ -n "$NM" ] || die "llvm-nm not found (install the Android NDK or LLVM)"

for ABI in $ABIS; do

# ------------------------------------------------------------------ build ---
echo "=== Building $ABI (docker, linux/amd64, TREZOR=$TREZOR) ==="
make -C "$XMR_DIR/external-libs" "$ABI" NPROC="$NPROC" TREZOR="$TREZOR"

OUT="$XMR_DIR/external-libs/$ABI"

# ----------------------------------------------------------------- verify ---
echo "=== Verifying built archives ($ABI) ==="

for lib in libwallet_api.a libwallet.a libversion.a libcommon.a libdevice_trezor.a; do
    [ -f "$OUT/monero/$lib" ] || die "$lib missing"
done

# 1. wallet2 version string
LC_ALL=C grep -aq "${MONERO_VERSION//./\\.}-" "$OUT/monero/libversion.a" \
    || die "libversion.a is not $MONERO_VERSION"

# 2. 0.18.5.4 DNSSEC root anchors: KSK-2024 (38696) in the built-in DS list
LC_ALL=C grep -aq 'IN DS 38696 ' "$OUT/monero/libcommon.a" \
    || die "libcommon.a lacks the KSK-2024 DS record (not 0.18.5.4 dns_utils?)"

# 3. 0.18.5.x wallet API: verifySignedMessageWithDetails must be defined
#    (the kit header declares it as a pure virtual; vtable order matters)
[ "$($NM -C "$OUT/monero/libwallet_api.a" 2>/dev/null | grep -c 'verifySignedMessageWithDetails')" -gt 0 ] \
    || die "verifySignedMessageWithDetails missing from libwallet_api.a"

# 4. monerujo delta present (Coins API)
[ "$($NM -C "$OUT/monero/libwallet_api.a" 2>/dev/null | grep -c 'CoinsImpl')" -gt 0 ] \
    || die "CoinsImpl missing from libwallet_api.a (monerujo patches not applied?)"

# 4b. patch 0009: the kit's JNI calls Wallet::abortDaemonRequests() through the vtable
[ "$($NM -C "$OUT/monero/libwallet_api.a" 2>/dev/null | grep -c 'WalletImpl::abortDaemonRequests')" -gt 0 ] \
    || die "WalletImpl::abortDaemonRequests missing from libwallet_api.a (patch 0009 not applied?)"

# 4c. patch 0010: doInit reads the CA file for use_ssl=true
LC_ALL=C grep -aq 'MONERO_TLS_CA_FILE' "$OUT/monero/libwallet_api.a" \
    || die "libwallet_api.a lacks MONERO_TLS_CA_FILE (patch 0010 not applied?)"

DT_OBJS=$($NM "$OUT/monero/libdevice_trezor.a" 2>/dev/null | grep -c '\.o:' || true)
DT_SIZE=$(wc -c < "$OUT/monero/libdevice_trezor.a")

if [ "$TREZOR" = "ON" ]; then
    [ -f "$OUT/libprotobuf.a" ] || die "libprotobuf.a missing"

    # 5. libdevice_trezor.a must contain real objects (the stub is ~5 KB, empty).
    # Count via nm object headers: macOS BSD ar cannot display GNU long-name
    # members (they list as opaque /NNN references).
    [ "$DT_OBJS" -ge 3 ] || die "libdevice_trezor.a has only $DT_OBJS objects - looks like a stub"
    [ "$DT_SIZE" -gt 1000000 ] || die "libdevice_trezor.a is only $DT_SIZE bytes - looks like a stub"

    # 6. real device_trezor symbols must be defined
    [ "$($NM "$OUT/monero/libdevice_trezor.a" 2>/dev/null | grep -c device_trezor_base)" -gt 0 ] \
        || die "device_trezor_base symbols missing from libdevice_trezor.a"

    # 7. wallet API must expose the device entry points
    [ "$($NM "$OUT/monero/libwallet_api.a" 2>/dev/null | grep -c createWalletFromDevice)" -gt 0 ] \
        || die "createWalletFromDevice missing from libwallet_api.a"
    [ "$($NM "$OUT/monero/libwallet_api.a" 2>/dev/null | grep -c coldKeyImageSync)" -gt 0 ] \
        || die "coldKeyImageSync missing from libwallet_api.a"

    # 8. protobuf sanity
    [ "$($NM "$OUT/libprotobuf.a" 2>/dev/null | grep -c MessageLite)" -gt 0 ] \
        || die "libprotobuf.a looks wrong (no MessageLite symbols)"

    echo "OK: $MONERO_VERSION, libdevice_trezor.a ($DT_OBJS objects, $DT_SIZE bytes), wallet API + protobuf verified"
else
    # 5. Trezor off: libdevice_trezor.a must be the upstream stub
    [ "$($NM "$OUT/monero/libdevice_trezor.a" 2>/dev/null | grep -c device_trezor_base)" -eq 0 ] \
        || die "libdevice_trezor.a has real Trezor objects but TREZOR=OFF"
    echo "OK: $MONERO_VERSION, Trezor off (libdevice_trezor.a stub, $DT_SIZE bytes), wallet API verified"
fi

# wallet2 itself references hw::trezor::register_all() in both modes (the
# stub defines it as a no-op), so this must resolve against libdevice_trezor.a.
[ "$($NM "$OUT/monero/libwallet.a" 2>/dev/null | grep -c '2hw6trezor12register_all')" -gt 0 ] \
    || echo "WARN: libwallet.a does not reference hw::trezor::register_all"

# ---------------------------------------------------------------- install ---
echo "=== Installing into monerokit/external-libs/$ABI ==="
DEST="$REPO_DIR/monerokit/external-libs/$ABI"
cp "$OUT"/monero/*.a "$DEST/monero/"

if [ "$TREZOR" = "ON" ]; then
    cp "$OUT/libprotobuf.a" "$DEST/libprotobuf.a"
    # libprotobuf.a is built with -g (autoconf default); strip debug info
    # (70 MB -> ~6 MB, symbol table kept - linking unaffected)
    if [ -n "$STRIP" ]; then
        "$STRIP" --strip-debug "$DEST/libprotobuf.a"
    else
        echo "WARN: llvm-strip not found; libprotobuf.a keeps debug info (~70 MB)"
    fi
else
    # a Trezor-off build must not leave a stale protobuf behind (CMakeLists
    # links it whenever the file exists)
    rm -f "$DEST/libprotobuf.a"
fi

done # ABI loop

# Keep the API header in sync with the built source. The kit copy must stay a
# byte-for-byte copy of the *patched* source header the archives were compiled
# from: the JNI layer calls through Monero::Wallet's vtable, so any drift in
# virtual order (e.g. 0.18.4.x's six background-sync virtuals, 0.18.5.x's
# verifySignedMessageWithDetails, monerujo's coins()) misaligns calls and
# crashes at runtime. Do not hand-edit the kit copy; add local API changes as
# a patch in scripts/patches/monero/ instead.
if ! diff -q "$MONERO_DIR/src/wallet/api/wallet2_api.h" \
             "$REPO_DIR/monerokit/external-libs/include/wallet2_api.h" >/dev/null; then
    echo "--- wallet2_api.h changed, updating kit copy"
    cp "$MONERO_DIR/src/wallet/api/wallet2_api.h" \
       "$REPO_DIR/monerokit/external-libs/include/wallet2_api.h"
fi

echo ""
echo "Done. Now build the kit to prove the link:"
echo "  cd $REPO_DIR && ./gradlew :monerokit:assembleDebug"
