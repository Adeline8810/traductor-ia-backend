$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# FFmpeg/ffprobe are required for WebM camera clips. Warn here so the backend
# can still start; the dubbing endpoint will reject before contacting Sync Labs.
if (-not $env:FFMPEG_PATH -and -not (Get-Command ffmpeg -ErrorAction SilentlyContinue)) {
    Write-Warning 'FFmpeg no está en PATH. Instálalo con: winget install "FFmpeg (Essentials Build)". Luego abre una nueva PowerShell y comprueba ffmpeg -version.'
}
if (-not $env:FFPROBE_PATH -and -not (Get-Command ffprobe -ErrorAction SilentlyContinue)) {
    Write-Warning 'ffprobe no está en PATH. Se instala junto con FFmpeg; comprueba ffprobe -version.'
}

$secureKey = Read-Host 'Clave API de sync. labs (entrada oculta; no se guarda en Git)' -AsSecureString
$secretPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureKey)
try {
    $env:SYNC_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($secretPointer)
    if ([string]::IsNullOrWhiteSpace($env:SYNC_API_KEY)) { throw 'La clave está vacía.' }
    $maven = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($maven) {
        & $maven.Source spring-boot:run
    } else {
        & .\mvnw.cmd spring-boot:run
    }
    exit $LASTEXITCODE
}
finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($secretPointer)
    Remove-Item Env:SYNC_API_KEY -ErrorAction SilentlyContinue
}
