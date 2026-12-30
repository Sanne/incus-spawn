@echo off
wsl.exe -d @DISTRO@ -u @USER@ --cd "%~dp0." --exec /bin/bash -c "source <(tr -d '\r' < ./wsl-ssh.cmd | sed -n '/^# WSL/,$p')" wsl-ssh %*
exit /b %errorlevel%
# WSL
# VS Code uses -T -D PORT HOST sh for the bootstrap.
port=
no_tty=false
want_port=false
for arg in "$@"; do
    if "$want_port"; then
        port=$arg
        want_port=false
    else
        case $arg in
            -T) no_tty=true ;;
            -D) want_port=true ;;
        esac
    fi
done
if ! "$no_tty" || [[ ! $port =~ ^[0-9]{1,5}$ ]] || ((10#$port < 1 || 10#$port > 65535)); then
    exec /usr/bin/ssh "$@"
fi

# Keep SSH's stdin connected to the bootstrap script piped in by VS Code.
exec 3<&0
exec 4< <(exec /usr/bin/ssh "$@" <&3 3<&-)
ssh_pid=$!
exec 3<&-
trap 'kill "$ssh_pid" 2>/dev/null || :' EXIT

# Keep the first byte as octal so even NUL and newline survive the probe.
first=$(LC_ALL=C od -An -N1 -to1 <&4) || exit 1
if [[ $first == *[0-7]* ]]; then
    if ! timeout 12s powershell.exe -NoProfile -NonInteractive -Command "
        \$until = [DateTime]::UtcNow.AddSeconds(8)
        do {
            \$client = [Net.Sockets.TcpClient]::new()
            try { \$client.Connect('127.0.0.1', $port); exit 0 }
            catch { Start-Sleep -Milliseconds 75 }
            finally { \$client.Dispose() }
        } while ([DateTime]::UtcNow -lt \$until)
        exit 1" </dev/null >/dev/null; then
        echo "Windows could not reach WSL SSH on port $port." >&2
        exit 1
    fi
    printf '%b' "\\0${first//[[:space:]]/}"
    cat <&4 || exit 1
fi
wait "$ssh_pid"
status=$?
trap - EXIT
exit "$status"
