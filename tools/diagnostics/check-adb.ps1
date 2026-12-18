param(
    [ValidateRange(1,65535)][int]$Port = 5037,
    [ValidateRange(100,10000)][int]$TimeoutMs = 2500,
    [switch]$Isolated
)
$ErrorActionPreference = 'Stop'

if ($Isolated) {
    if (-not $PSBoundParameters.ContainsKey('Port')) { $Port = 5057 }
    if ($Port -eq 5037) { throw 'Use a separate port for the temporary ADB server' }
    $server = Start-Process -FilePath (Get-Command adb.exe).Source -WindowStyle Hidden -PassThru -ArgumentList @(
        '-P', "$Port", 'server', 'nodaemon'
    )
    try {
        Start-Sleep -Milliseconds 1500
        if ($server.HasExited) { throw 'The temporary ADB server could not start' }
        & $PSCommandPath -Port $Port -TimeoutMs $TimeoutMs
    } finally {
        if (-not $server.HasExited) { Stop-Process -InputObject $server }
    }
    return
}

# 直接查询已运行的本机 ADB 服务，避免客户端在版本不匹配时自动重启服务。
function Read-AdbBytes([System.IO.Stream]$Stream, [int]$Count) {
    $buffer = New-Object byte[] $Count
    $offset = 0
    while ($offset -lt $Count) {
        $received = $Stream.Read($buffer, $offset, $Count - $offset)
        if ($received -eq 0) { throw 'ADB closed the stream early' }
        $offset += $received
    }
    return [Text.Encoding]::UTF8.GetString($buffer)
}

function Get-AdbHostReply([string]$Command) {
    $client = New-Object Net.Sockets.TcpClient
    try {
        if (-not $client.ConnectAsync('127.0.0.1', $Port).Wait($TimeoutMs)) {
            throw "TCP timeout at 127.0.0.1:$Port (before ADB protocol)"
        }
        $stream = $client.GetStream()
        $stream.ReadTimeout = $TimeoutMs
        $stream.WriteTimeout = $TimeoutMs
        $request = [Text.Encoding]::ASCII.GetBytes(('{0:x4}' -f $Command.Length) + $Command)
        $stream.Write($request, 0, $request.Length)
        $status = Read-AdbBytes $stream 4
        if ($status -notin 'OKAY','FAIL') { throw 'Unexpected protocol on ADB port' }
        $length = [Convert]::ToInt32((Read-AdbBytes $stream 4), 16)
        if ($length -lt 0 -or $length -gt 65535) { throw 'Invalid ADB reply length' }
        $reply = Read-AdbBytes $stream $length
        if ($status -eq 'FAIL') { throw $reply }
        return $reply
    } finally { $client.Dispose() }
}

$version = Get-AdbHostReply 'host:version'
$rows = (Get-AdbHostReply 'host:devices-l') -split '\n' | Where-Object { $_.Trim() }
"ADB 127.0.0.1:$Port protocol $([Convert]::ToInt32($version,16)), devices $(@($rows).Count)"
# 只显示设备类型和状态，避免暴露真机标识。
foreach ($row in $rows) {
    $serial,$state,$details = $row.Trim() -split '\s+',3
    $kind = if ($serial -match '^emulator-\d+$') { $serial } else { 'device' }
    "$kind $state"
}
