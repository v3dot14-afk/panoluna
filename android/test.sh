#!/usr/bin/env bash
#
# Проверяет логику, выполняемую на JVM без Android: UCD2/protobuf, план съёмки,
# диапазоны гимбала и сопоставление ответов на тестовом локальном TCP-сервере.
# Это не заменяет проверку физического поведения камеры на устройстве.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$ROOT/app"
TOOLS="$ROOT/tools"
WORK="${TMPDIR:-/tmp}/panoluna-test"

find_java() {
    if command -v javac >/dev/null 2>&1; then
        JH="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
        JAVA="$JH/bin/java"
        return
    fi
    if command -v java >/dev/null 2>&1; then
        JH="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
        JAVA="$JH/bin/java"
        return
    fi
    if python3 -c "import jdk4py" >/dev/null 2>&1; then
        JH="$(python3 -c 'import jdk4py; print(jdk4py.JAVA_HOME)')"
        JAVA="$JH/bin/java"
        return
    fi
    echo "serve un JDK: pip3 install --break-system-packages jdk4py" >&2
    exit 1
}
find_java

rm -rf "$WORK"
mkdir -p "$WORK/classes" "$WORK/stubs/android/net" "$WORK/stubs/android/os" \
    "$WORK/stubs/android/util" "$WORK/stubs/com/panoluna/app/data"
cat > "$WORK/stubs/android/net/Network.java" <<'JAVA'
package android.net;

import java.io.IOException;
import java.net.Socket;

public class Network {
    public void bindSocket(Socket socket) throws IOException { }
}
JAVA
cat > "$WORK/stubs/android/util/Log.java" <<'JAVA'
package android.util;

public final class Log {
    public static int w(String tag, String message) { return 0; }
}
JAVA
cat > "$WORK/stubs/android/os/Looper.java" <<'JAVA'
package android.os;

public final class Looper {
    public static Looper getMainLooper() { return new Looper(); }
}
JAVA
cat > "$WORK/stubs/android/os/Handler.java" <<'JAVA'
package android.os;

public class Handler {
    public Handler(Looper looper) { }
    public boolean post(Runnable runnable) { runnable.run(); return true; }
}
JAVA
cat > "$WORK/stubs/com/panoluna/app/data/Settings.java" <<'JAVA'
package com.panoluna.app.data;

public final class Settings {
    private final long requestTimeoutMs;
    public Settings() { this(600L); }
    public Settings(long requestTimeoutMs) { this.requestTimeoutMs = requestTimeoutMs; }
    public long getRequestTimeoutMs() { return requestTimeoutMs; }
    public String getHost() { return "127.0.0.1"; }
    public int getPort() { return 6666; }
    public boolean isInvertPan() { return false; }
    public boolean isInvertTilt() { return false; }
}
JAVA
"$JAVA" -jar "$TOOLS/ecj-3.45.0.jar" \
    -source 1.8 -target 1.8 -nowarn -encoding UTF-8 \
    -d "$WORK/classes" \
    "$WORK/stubs/android/net/Network.java" \
    "$WORK/stubs/android/os/Looper.java" \
    "$WORK/stubs/android/os/Handler.java" \
    "$WORK/stubs/android/util/Log.java" \
    "$WORK/stubs/com/panoluna/app/data/Settings.java" \
    "$APP/java/com/panoluna/app/proto/Proto.java" \
    "$APP/java/com/panoluna/app/proto/ProtoCodes.java" \
    "$APP/java/com/panoluna/app/proto/Messages.java" \
    "$APP/java/com/panoluna/app/proto/Ucd2.java" \
    "$APP/java/com/panoluna/app/net/CameraConnection.java" \
    "$APP/java/com/panoluna/app/camera/PanoPlan.java" \
    "$APP/java/com/panoluna/app/camera/AngleTestPlan.java" \
    "$APP/java/com/panoluna/app/camera/GimbalRangePlan.java" \
    "$APP/java/com/panoluna/app/camera/CameraClient.java" \
    "$APP/java/com/panoluna/app/camera/Gimbal.java" \
    "$TOOLS/Smoke.java" \
    "$TOOLS/TransportSmoke.java" \
    "$TOOLS/GimbalSmoke.java"
"$JAVA" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$WORK/classes" Smoke
"$JAVA" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$WORK/classes" TransportSmoke
"$JAVA" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$WORK/classes" GimbalSmoke
