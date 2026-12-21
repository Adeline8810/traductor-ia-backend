$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (-not $env:FFMPEG_PATH) {
    $ffmpegCommand = Get-Command ffmpeg -ErrorAction SilentlyContinue
    if ($ffmpegCommand) { $env:FFMPEG_PATH = $ffmpegCommand.Source }
}
if (-not $env:FFMPEG_PATH -or -not (Test-Path -LiteralPath $env:FFMPEG_PATH)) {
    Write-Error 'Instala FFmpeg y agrega ffmpeg.exe al PATH, o define FFMPEG_PATH con la ruta completa a ffmpeg.exe. No se enviará ningún vídeo hasta que exista.'
}

$secureKey = Read-Host 'Clave API de ElevenLabs (entrada oculta; no se guarda en Git)' -AsSecureString
$secretPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureKey)
try {
    $env:ELEVENLABS_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($secretPointer)
    if ([string]::IsNullOrWhiteSpace($env:ELEVENLABS_API_KEY)) { throw 'La clave está vacía.' }
    & .\mvnw.cmd spring-boot:run
    exit $LASTEXITCODE
}
finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($secretPointer)
    Remove-Item Env:ELEVENLABS_API_KEY -ErrorAction SilentlyContinue
}
