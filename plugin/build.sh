#!/usr/bin/env bash
# Gradle なしでビルドする。稼働中の Paper サーバーの libraries/ と plugins/ を
# そのままクラスパスに使うので、「サーバーと同じ API バージョンでビルドされている」ことが
# 構造上保証される。隣の /opt/mcrpg /opt/animllm の build.sh と同じやり方。
#
# このプラグインは custom_data のトップレベルキーを読むために NMS を 1 か所だけ使う
# (Nms.java)。Paper の公開 API に CUSTOM_DATA が無いため。よって libraries/ と plugins/ に
# 加えて versions/<ver>/paper-<ver>.jar (Mojang マップ済みの実サーバー jar) も CP に足す。
#
# 環境は MMOCB_SERVER / MMOCB_JDK / MMOCB_DEPLOY で上書きする。
set -euo pipefail
cd "$(dirname "$0")"

# --- Paper サーバーを決める --------------------------------------------------
# 明示指定が無ければ、libraries/ を持つ既知の候補から先頭を採る。
# どれを採ったか必ず表示する。黙って別サーバーの API でビルドされるのが一番怖い。
if [ -n "${MMOCB_SERVER:-}" ]; then
  SERVER="$MMOCB_SERVER"
else
  SERVER=""
  for cand in /opt/animllm-mc /opt/dev/mcpvp /opt/dev/mcpvp2 /c/work/paper-server; do
    if [ -d "$cand/libraries" ]; then SERVER="$cand"; break; fi
  done
  [ -n "$SERVER" ] || { echo "Paper サーバーが見つからない。MMOCB_SERVER で指定する" >&2; exit 1; }
fi
[ -d "$SERVER/libraries" ] || { echo "libraries が無い: $SERVER (一度サーバーを起動する)" >&2; exit 1; }

# --- JDK を決める ------------------------------------------------------------
# PATH の java が 17 の環境があるので、素性を確かめずに使わない。21 未満は弾く。
if [ -n "${MMOCB_JDK:-}" ]; then
  JAVAC="$MMOCB_JDK/bin/javac"; JAR="$MMOCB_JDK/bin/jar"
else
  JAVAC="$(command -v javac || true)"; JAR="$(command -v jar || true)"
fi
[ -x "${JAVAC:-}" ] || { echo "javac が無い (MMOCB_JDK で指定する)" >&2; exit 1; }
JAVAC_MAJOR="$("$JAVAC" -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p')"
[ "${JAVAC_MAJOR:-0}" -ge 21 ] || { echo "javac が 21 未満 ($JAVAC_MAJOR)。Paper 1.21 は Java 21 必須" >&2; exit 1; }

# --- NMS の実サーバー jar を決める ------------------------------------------
# version_history.json の現行 MC 版に合わせた versions/<ver>/paper-<ver>.jar を採る。
# NMS はバージョンで綴りが変わりうるので、走っている版と一致させるのが要点。
NMS_JAR=""
MC_VER="$(sed -n 's/.*"currentVersion":"[^"]*(MC: \([0-9.]*\)).*/\1/p' "$SERVER/version_history.json" 2>/dev/null || true)"
if [ -n "$MC_VER" ] && [ -f "$SERVER/versions/$MC_VER/paper-$MC_VER.jar" ]; then
  NMS_JAR="$SERVER/versions/$MC_VER/paper-$MC_VER.jar"
else
  # フォールバック: versions/ の中で一番新しい paper-*.jar
  NMS_JAR="$(find "$SERVER/versions" -name 'paper-*.jar' 2>/dev/null | sort -V | tail -1 || true)"
fi
[ -n "$NMS_JAR" ] && [ -f "$NMS_JAR" ] || {
  echo "NMS サーバー jar が見つからない ($SERVER/versions/<ver>/paper-<ver>.jar)。" >&2
  echo "custom_data の読み取りに要る。一度サーバーを起動する。" >&2
  exit 1
}

# --- クラスパス --------------------------------------------------------------
# libraries/ = Paper 本体 + adventure。plugins/ = MMOItems + MythicLib ほか。
# NMS_JAR = craftbukkit + net.minecraft (custom_data 読み取り用)。
CP_RAW="$(find "$SERVER/libraries" -name '*.jar' | tr '\n' ':')"
CP_RAW="$CP_RAW$(find "$SERVER/plugins" -maxdepth 1 -name '*.jar' | tr '\n' ':')"
CP_RAW="$CP_RAW$NMS_JAR"
if command -v cygpath > /dev/null; then
  CP="$(cygpath -w -p "$CP_RAW")"
else
  CP="$CP_RAW"
fi

# MMOItems / MythicLib はコンパイルに必須。無ければ先に理由を出す。
for need in mmoitems mythiclib; do
  if ! echo "$CP_RAW" | tr ':' '\n' | grep -qi "$need"; then
    echo "$need の jar が $SERVER/plugins に無い。カタログ生成に必須" >&2
    exit 1
  fi
done

echo "server: $SERVER${MMOCB_DEPLOY:+  (deploy -> $MMOCB_DEPLOY)}"
echo "javac : $JAVAC ($JAVAC_MAJOR)"
echo "nms   : $NMS_JAR"

rm -rf out
mkdir -p out
mapfile -t SOURCES < <(find src -name '*.java')
# NMS を参照するので Xlint の一部を落とす (deprecation/内部 API の警告は想定内)。
"$JAVAC" -encoding UTF-8 --release 21 -Xlint:all,-classfile,-serial,-path,-deprecation -proc:none -cp "$CP" -d out "${SOURCES[@]}"

cp -r resources/. out/
"$JAR" cf MMOCreativeBridge.jar -C out .
echo "built: $(pwd)/MMOCreativeBridge.jar"

# 第 1 引数に deploy を渡すとサーバーの plugins/ へ置く。配置先は MMOCB_DEPLOY で分けられる。
DEPLOY="${MMOCB_DEPLOY:-$SERVER}"
if [ "${1:-}" = "deploy" ]; then
  cp MMOCreativeBridge.jar "$DEPLOY/plugins/MMOCreativeBridge.jar"
  echo "deployed -> $DEPLOY/plugins/MMOCreativeBridge.jar"
fi
