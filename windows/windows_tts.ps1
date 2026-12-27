param(
  [Parameter(Mandatory=$true)][ValidateSet("en","zh")][string]$Language,
  [Parameter(Mandatory=$true)][double]$Rate,
  [Parameter(Mandatory=$true)][string]$Output
)
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Speech
$engine = New-Object System.Speech.Synthesis.SpeechSynthesizer
try {
  $encoded = [Console]::In.ReadToEnd().Trim()
  $json = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($encoded))
  $payload = $json | ConvertFrom-Json
  $text = [string]$payload.text
  if ([string]::IsNullOrWhiteSpace($text)) { throw "语音内容为空" }
  $voices = @($engine.GetInstalledVoices() | Where-Object { $_.Enabled })
  if ($Language -eq "en") {
    $voice = $voices | Where-Object { $_.VoiceInfo.Name -eq "Microsoft Zira Desktop" } | Select-Object -First 1
    if (-not $voice) { $voice = $voices | Where-Object { $_.VoiceInfo.Culture.TwoLetterISOLanguageName -eq "en" } | Select-Object -First 1 }
  } else {
    $voice = $voices | Where-Object { $_.VoiceInfo.Name -eq "Microsoft Huihui Desktop" } | Select-Object -First 1
    if (-not $voice) { $voice = $voices | Where-Object { $_.VoiceInfo.Culture.TwoLetterISOLanguageName -eq "zh" } | Select-Object -First 1 }
  }
  if (-not $voice) {
    if ($Language -eq "en") { throw "No installed Windows English voice" }
    throw "No installed Windows Chinese voice"
  }
  $engine.SelectVoice($voice.VoiceInfo.Name)
  $engine.Rate = [Math]::Max(-10, [Math]::Min(10, [int][Math]::Round(($Rate - 1.0) * 12.0)))
  $engine.Volume = 100
  $engine.SetOutputToWaveFile($Output)
  $engine.Speak($text)
  $engine.SetOutputToNull()
} finally {
  $engine.Dispose()
}
