$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$secureKey = Read-Host 'ElevenLabs API key (hidden; free-plan TTS only)' -AsSecureString
$secretPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureKey)
try {
    $env:ELEVENLABS_API_KEY = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($secretPointer)
    if ([string]::IsNullOrWhiteSpace($env:ELEVENLABS_API_KEY)) { throw 'The API key is empty.' }
    & mvn spring-boot:run
    exit $LASTEXITCODE
}
finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($secretPointer)
    Remove-Item Env:ELEVENLABS_API_KEY -ErrorAction SilentlyContinue
}
