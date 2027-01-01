param(
  [string[]]$AudioQueueId = @(),
  [switch]$AllReadyAudio,
  [string]$TargetPackage = ''
)

$ErrorActionPreference = 'Stop'

$projectRoot = Split-Path -Parent $PSScriptRoot
$adbCommand = Get-Command adb.exe -ErrorAction SilentlyContinue
$adbCandidates = @(
  if ($adbCommand) { $adbCommand.Source }
  if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe' }
  if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }
  if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe' }
)
$adb = @($adbCandidates | Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) } | Select-Object -First 1)
if (-not $adb) { $adb = 'adb.exe' }
$phonePackageCandidates = @('com.bxyxg.englishthreeinone', 'com.bxyxg.englishthreeinone.seamless', 'com.bxyxg.englishthreeinone.seamless.parallel')
$pcApi = 'http://127.0.0.1:8790'
$phoneApi = 'http://127.0.0.1:18791'

function Merge-Rows {
  param([object[]]$Left, [object[]]$Right, [string[]]$KeyFields, [string]$TimestampField)
  $map = [Collections.Generic.Dictionary[string,object]]::new([StringComparer]::Ordinal)
  foreach ($row in (@($Left) + @($Right))) {
    if ($null -eq $row) { continue }
    $parts = foreach ($field in $KeyFields) { [string]$row.$field }
    $key = [string]::Join([char]31, [string[]]$parts)
    if (-not $map.ContainsKey($key)) { $map[$key] = $row; continue }
    if ($TimestampField) {
      $incoming = [string]$row.$TimestampField
      $current = [string]$map[$key].$TimestampField
      if ($incoming -gt $current) { $map[$key] = $row }
    }
  }
  return @($map.Values)
}

function Merge-States {
  param([object[]]$Left, [object[]]$Right)
  $map = [Collections.Generic.Dictionary[string,object]]::new([StringComparer]::Ordinal)
  foreach ($row in (@($Left) + @($Right))) {
    if ($null -eq $row -or -not $row.word_key) { continue }
    $key = [string]$row.word_key
    if (-not $map.ContainsKey($key)) { $map[$key] = $row; continue }
    $current = $map[$key]
    foreach ($dimension in @('l','s')) {
      $timeField = "${dimension}_updated_at"
      $levelField = "${dimension}_level"
      $dueField = "${dimension}_due_at"
      if ([string]$row.$timeField -gt [string]$current.$timeField) {
        $current | Add-Member -NotePropertyName $timeField -NotePropertyValue $row.$timeField -Force
        $current | Add-Member -NotePropertyName $levelField -NotePropertyValue $row.$levelField -Force
        $current | Add-Member -NotePropertyName $dueField -NotePropertyValue $row.$dueField -Force
      }
    }
    if ([string]$row.global_skip_updated_at -gt [string]$current.global_skip_updated_at) {
      $current | Add-Member -NotePropertyName 'global_skip_updated_at' -NotePropertyValue $row.global_skip_updated_at -Force
      $current | Add-Member -NotePropertyName 'global_skip' -NotePropertyValue $row.global_skip -Force
    }
  }
  return @($map.Values)
}

function Parse-JsonOrDefault {
  param([string]$Text, $DefaultValue)
  if ([string]::IsNullOrWhiteSpace($Text)) { return $DefaultValue }
  return (ConvertFrom-Json -InputObject $Text)
}

if (-not (Get-Command $adb -ErrorAction SilentlyContinue)) { throw "找不到 ADB：$adb；请将 adb.exe 加入 PATH，或设置 ANDROID_SDK_ROOT。" }
$deviceLines = @(& $adb devices)
$readyDevices = @($deviceLines | Where-Object { $_ -match '^\S+\s+device$' })
if ($readyDevices.Count -ne 1) { throw '请只连接一台手机，并在手机上允许 USB 调试。' }
$serial = ($readyDevices[0] -split '\s+')[0]
if (-not [string]::IsNullOrWhiteSpace($TargetPackage)) {
  if ($phonePackageCandidates -notcontains $TargetPackage) { throw "指定的目标包名不受支持：$TargetPackage" }
  $targetPaths = @(& $adb -s $serial shell pm path $TargetPackage)
  if ($targetPaths -notmatch 'package:') { throw "手机未安装指定目标包：$TargetPackage" }
  $phonePackage = $TargetPackage
} else {
  $installedPackages = @(
    foreach ($candidate in $phonePackageCandidates) {
      $packagePaths = @(& $adb -s $serial shell pm path $candidate)
      if ($packagePaths -match 'package:') { $candidate }
    }
  )
  if ($installedPackages.Count -eq 0) { throw "没有检测到英语三合一学习应用（候选包名：$($phonePackageCandidates -join ', ')）。" }
  if ($installedPackages.Count -gt 1) { throw "检测到多个英语三合一包名；请用 -TargetPackage 明确指定同步目标。" }
  $phonePackage = $installedPackages[0]
}
& $adb -s $serial shell monkey -p $phonePackage 1 | Out-Null
if ($LASTEXITCODE -ne 0) { throw '启动手机学习应用失败。' }
& $adb -s $serial forward --remove tcp:18791 2>$null | Out-Null
& $adb -s $serial forward tcp:18791 tcp:8790 | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'ADB USB 端口转发失败。' }

$pcReady = $false
$phoneReady = $false
for ($i = 0; $i -lt 45; $i++) {
  try { $pcHealth = Invoke-RestMethod "$pcApi/api/health" -TimeoutSec 2; $pcReady = $true } catch {}
  try { $phoneHealth = Invoke-RestMethod "$phoneApi/api/health" -TimeoutSec 2; $phoneReady = $true } catch {}
  if ($pcReady -and $phoneReady) { break }
  Start-Sleep -Seconds 1
}
if (-not $pcReady) { throw '电脑端服务没有运行，请先启动英语三合一学习系统。' }
if (-not $phoneReady) { throw '手机本地服务没有就绪；请保持手机解锁后重新运行。' }

$backupDir = Join-Path $projectRoot ("exports\USB同步备份\" + (Get-Date -Format 'yyyyMMdd_HHmmss'))
New-Item -ItemType Directory -Path $backupDir -Force | Out-Null
$pcBackup = Join-Path $backupDir '电脑同步前.json'
$phoneBackup = Join-Path $backupDir '手机同步前.json'
Invoke-WebRequest "$pcApi/api/export" -OutFile $pcBackup -TimeoutSec 90
Invoke-WebRequest "$phoneApi/api/export" -OutFile $phoneBackup -TimeoutSec 90
$pc = Get-Content -LiteralPath $pcBackup -Raw -Encoding utf8 | ConvertFrom-Json
$phone = Get-Content -LiteralPath $phoneBackup -Raw -Encoding utf8 | ConvertFrom-Json

$merged = $pc
$merged.exported_at = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
$merged.states = @(Merge-States @($pc.states) @($phone.states))
$merged.events = @(Merge-Rows @($pc.events) @($phone.events) @('event_uuid') $null)
$merged.study_packs = @(Merge-Rows @($pc.study_packs) @($phone.study_packs) @('pack_id') $null)
$merged.vocabulary_tasks = @(Merge-Rows @($pc.vocabulary_tasks) @($phone.vocabulary_tasks) @('task_id') $null)
$merged.pack_articles = @(Merge-Rows @($pc.pack_articles) @($phone.pack_articles) @('pack_id','article_id') $null)
$merged.pack_words = @(Merge-Rows @($pc.pack_words) @($phone.pack_words) @('pack_id','word_key') $null)
$merged.word_occurrences = @(Merge-Rows @($pc.word_occurrences) @($phone.word_occurrences) @('pack_id','article_id','unit_index','ordinal') $null)
$merged.due_snapshots = @(Merge-Rows @($pc.due_snapshots) @($phone.due_snapshots) @('event_uuid') $null)
$merged.rating_requests = @(Merge-Rows @($pc.rating_requests) @($phone.rating_requests) @('request_id') $null)
$merged.activity_sessions = @(Merge-Rows @($pc.activity_sessions) @($phone.activity_sessions) @('session_id') 'updated_at')
$merged.study_sessions = @(Merge-Rows @($pc.study_sessions) @($phone.study_sessions) @('session_id') 'updated_at')
$merged.spelling_attempts = @(Merge-Rows @($pc.spelling_attempts) @($phone.spelling_attempts) @('attempt_id') $null)
$merged.playback_progress = @(Merge-Rows @($pc.playback_progress) @($phone.playback_progress) @('pack_id','article_id') 'updated_at')
$merged.article_listen_progress = @(Merge-Rows @($pc.article_listen_progress) @($phone.article_listen_progress) @('article_id') 'updated_at')
$merged.article_reader_progress = @(Merge-Rows @($pc.article_reader_progress) @($phone.article_reader_progress) @('article_id') 'updated_at')
$merged.sentence_flags = @(Merge-Rows @($pc.sentence_flags) @($phone.sentence_flags) @('flag_id') $null)
$merged.pack_schedule = @(Merge-Rows @($pc.pack_schedule) @($phone.pack_schedule) @('pack_id','role') 'updated_at')
$merged.legacy_evidence = @(Merge-Rows @($pc.legacy_evidence) @($phone.legacy_evidence) @('source','word_key') 'imported_at')

$mergedFile = Join-Path $backupDir '双端合并结果.json'
$payload = ConvertTo-Json -InputObject $merged -Depth 100 -Compress
[IO.File]::WriteAllText($mergedFile, $payload, [Text.UTF8Encoding]::new($false))
$pcImport = Invoke-RestMethod -Method Post -Uri "$pcApi/api/import" -ContentType 'application/json; charset=utf-8' -Body $payload -TimeoutSec 180
$phoneImport = Invoke-RestMethod -Method Post -Uri "$phoneApi/api/import" -ContentType 'application/json; charset=utf-8' -Body $payload -TimeoutSec 180

# Newly added bilingual article TXT files can travel over the same USB tunnel.
# The Android app stores them in its private book directory and extends its own
# manifest, so later additions do not require rebuilding the APK.
$articleSyncAdded = 0
$articleSyncSkipped = 0
$articleSyncFailures = [Collections.Generic.List[string]]::new()
try {
  $projectConfigPath = Join-Path $projectRoot 'config.json'
  if (-not (Test-Path -LiteralPath $projectConfigPath -PathType Leaf)) {
    $projectConfigPath = Join-Path $projectRoot 'windows\config.json'
  }
  $projectConfig = Get-Content -LiteralPath $projectConfigPath -Raw -Encoding utf8 | ConvertFrom-Json
  $articleRoot = [IO.Path]::GetFullPath([string]$projectConfig.fish_source_root)
  if (-not (Test-Path -LiteralPath $articleRoot -PathType Container)) { throw "找不到文章库目录：$articleRoot" }
  $phoneArticleIds = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
  $page = 0
  do {
    $indexPage = Invoke-RestMethod "$phoneApi/api/articles?status=all&q=&page=$page&limit=500" -TimeoutSec 30
    foreach ($article in @($indexPage.items)) { if ($article.id) { $null = $phoneArticleIds.Add([string]$article.id) } }
    $page++
  } while ($indexPage.has_more -and $page -lt 400)
  $rootPrefix = $articleRoot.TrimEnd([char[]]@('\','/')) + [IO.Path]::DirectorySeparatorChar
  foreach ($file in Get-ChildItem -LiteralPath $articleRoot -Filter '*.txt' -File -Recurse -ErrorAction SilentlyContinue) {
    if ($file.FullName -match '[\\/]\.usb-articles[\\/]') { continue }
    $relativePath = $file.FullName.Substring($rootPrefix.Length).Replace('\','/')
    $pathBytes = [Text.Encoding]::UTF8.GetBytes($relativePath)
    $sha256 = [Security.Cryptography.SHA256]::Create()
    try { $pathHash = [BitConverter]::ToString($sha256.ComputeHash($pathBytes)).Replace('-','').ToLowerInvariant() }
    finally { $sha256.Dispose() }
    $id = $pathHash.Substring(0,24)
    if ($phoneArticleIds.Contains($id)) { continue }
    if ($file.Length -lt 32 -or $file.Length -gt 100MB) { $articleSyncSkipped++; continue }
    $stream = [IO.File]::OpenRead($file.FullName)
    try {
      $headerBytes = [byte[]]::new([Math]::Min(8192, [int]$file.Length))
      $read = $stream.Read($headerBytes, 0, $headerBytes.Length)
      $header = [Text.Encoding]::UTF8.GetString($headerBytes, 0, $read)
    } finally { $stream.Dispose() }
    if (-not ($header.Contains('[[FTTS:UNIT=') -and $header.Contains('[[FTTS:EN]]') -and $header.Contains('[[FTTS:ZH]]'))) { $articleSyncSkipped++; continue }
    try {
      $sha = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
      $encodedPath = [Uri]::EscapeDataString($relativePath)
      $null = Invoke-WebRequest -Method Put -Uri "$phoneApi/api/usb-sync/article/$id`?path=$encodedPath&sha256=$sha" -InFile $file.FullName -ContentType 'text/plain; charset=utf-8' -TimeoutSec 180
      $null = $phoneArticleIds.Add($id)
      $articleSyncAdded++
      Write-Host "已同步新文章：$relativePath"
    } catch { $articleSyncFailures.Add("$relativePath：$($_.Exception.Message)") }
  }
} catch { $articleSyncFailures.Add("文章增量同步未完成：$($_.Exception.Message)") }

# Move only content-addressed, ready WAV assets over the existing USB ADB tunnel.
# PC audio remains outside Git and the phone stores it below its permanent learning-audio directory.
$audioQueuesSynced = 0
$audioObjectsSent = 0
$audioFailures = [Collections.Generic.List[string]]::new()
$phoneAudioSupported = $true
try { $null = Invoke-RestMethod "$phoneApi/api/offline-audio/queues" -TimeoutSec 20 }
catch { $phoneAudioSupported = $false; Write-Warning '手机版本暂不支持离线音频接口；本轮已完成的进度同步保留，音频未传输。' }
$pcAudio = Invoke-RestMethod "$pcApi/api/offline-audio/queues" -TimeoutSec 30
$readyQueues = @($pcAudio.queues | Where-Object { $_.ready -and $_.queue_id })
$selectedIds = @($AudioQueueId | Where-Object { $_ } | Select-Object -Unique)
if ($AllReadyAudio) { $selectedIds = @($readyQueues | ForEach-Object { [string]$_.queue_id }) }
elseif ($selectedIds.Count -eq 0 -and $readyQueues.Count -gt 0) {
  Write-Host '可同步的离线音频队列（默认不会全部复制到手机）：'
  foreach ($entry in $readyQueues) { Write-Host ("{0} | {1} | {2} 项 | {3:N1} MB" -f $entry.queue_id,$entry.title,$entry.item_count,([double]$entry.total_bytes/1MB)) }
  $answer = Read-Host '输入要同步的队列 ID（逗号分隔），或直接回车跳过音频'
  if (-not [string]::IsNullOrWhiteSpace($answer)) { $selectedIds = @($answer.Split(',') | ForEach-Object { $_.Trim() } | Where-Object { $_ } | Select-Object -Unique) }
}
$selectedQueues = @($readyQueues | Where-Object { $selectedIds -contains [string]$_.queue_id })
if ($selectedIds.Count -gt 0 -and $selectedQueues.Count -ne $selectedIds.Count) { Write-Warning '部分输入的队列 ID 不存在或尚未 ready，已忽略。' }
if (-not $phoneAudioSupported) { $selectedQueues = @() }
$uniqueObjects = @{}
foreach ($queueRef in $selectedQueues) {
  $queue = Invoke-RestMethod "$pcApi/api/offline-audio/queue/$($queueRef.queue_id)" -TimeoutSec 60
  foreach ($audioItem in @($queue.items)) { $sha=[string]$audioItem.audio_sha256; if ($sha -match '^[0-9a-f]{64}$' -and -not $uniqueObjects.ContainsKey($sha)) { $uniqueObjects[$sha]=[int64]$audioItem.bytes } }
}
$uniqueBytes = [int64]0; foreach ($bytes in $uniqueObjects.Values) { $uniqueBytes += [int64]$bytes }
Write-Host ("准备同步 {0} 个队列、{1} 个去重音频对象，最多 {2:N1} MB。" -f $selectedQueues.Count,$uniqueObjects.Count,([double]$uniqueBytes/1MB))
foreach ($queueRef in $selectedQueues) {
  $queue = Invoke-RestMethod "$pcApi/api/offline-audio/queue/$($queueRef.queue_id)" -TimeoutSec 60
  $queueFailed = $false
  foreach ($audioItem in @($queue.items)) {
    $sha = [string]$audioItem.audio_sha256
    if ($sha -notmatch '^[0-9a-f]{64}$') { throw "离线队列中出现无效 SHA-256：$($queueRef.queue_id)" }
    try {
      $bytes = [int64]$audioItem.bytes
      $present = Invoke-RestMethod "$phoneApi/api/offline-audio/has?sha256=$sha&bytes=$bytes" -TimeoutSec 120
      if (-not $present.present) {
        $tempAudio = [IO.Path]::Combine([IO.Path]::GetTempPath(), "english-three-in-one-$sha.wav")
        try {
          Invoke-WebRequest "$pcApi/api/offline-audio/object/$sha" -OutFile $tempAudio -TimeoutSec 180
          if ((Get-Item -LiteralPath $tempAudio).Length -ne $bytes) { throw '电脑端对象长度与队列清单不一致。' }
          Invoke-WebRequest -Method Put -Uri "$phoneApi/api/offline-audio/object/$sha" -InFile $tempAudio -ContentType 'audio/wav' -TimeoutSec 180 | Out-Null
          $audioObjectsSent++
        }
        finally { Remove-Item -LiteralPath $tempAudio -Force -ErrorAction SilentlyContinue }
        $present = Invoke-RestMethod "$phoneApi/api/offline-audio/has?sha256=$sha&bytes=$bytes" -TimeoutSec 120
        if (-not $present.present) { throw '手机复核哈希失败，队列不会导入。' }
      }
    }
    catch { $audioFailures.Add(("{0}: {1}" -f $queueRef.queue_id,$_.Exception.Message)); $queueFailed=$true; break }
  }
  if ($queueFailed) { Write-Warning "队列 $($queueRef.queue_id) 有对象传输失败；下次重跑会复核并补传。"; continue }
  try {
    $queueJson = ConvertTo-Json -InputObject $queue -Depth 100 -Compress
    Invoke-RestMethod -Method Post -Uri "$phoneApi/api/offline-audio/queue-import" -ContentType 'application/json; charset=utf-8' -Body $queueJson -TimeoutSec 180 | Out-Null
    $audioQueuesSynced++
  } catch { $audioFailures.Add(("{0}: 导入失败，{1}" -f $queueRef.queue_id,$_.Exception.Message)); Write-Warning "队列 $($queueRef.queue_id) 导入失败；已传对象保留，下次可重试。" }
}

foreach ($targetApi in @($pcApi,$phoneApi)) {
  foreach ($session in @($merged.activity_sessions)) {
    $body = [ordered]@{session_id=$session.session_id;scope_key=$session.scope_key;mode=$session.mode;cursor=$session.cursor;queue=(Parse-JsonOrDefault ([string]$session.queue_json) @());state=(Parse-JsonOrDefault ([string]$session.state_json) @{});status=$session.status}
    $json = ConvertTo-Json -InputObject $body -Depth 100 -Compress
    Invoke-RestMethod -Method Post -Uri "$targetApi/api/activity-session" -ContentType 'application/json; charset=utf-8' -Body $json -TimeoutSec 30 | Out-Null
  }
  foreach ($session in @($merged.study_sessions)) {
    $body = [ordered]@{session_id=$session.session_id;pack_id=$session.pack_id;mode=$session.mode;cursor=$session.cursor;queue=(Parse-JsonOrDefault ([string]$session.queue_json) @());state=(Parse-JsonOrDefault ([string]$session.state_json) @{});status=$session.status}
    $json = ConvertTo-Json -InputObject $body -Depth 100 -Compress
    Invoke-RestMethod -Method Post -Uri "$targetApi/api/session" -ContentType 'application/json; charset=utf-8' -Body $json -TimeoutSec 30 | Out-Null
  }
}

$pcAfter = Invoke-RestMethod "$pcApi/api/health" -TimeoutSec 10
$phoneAfter = Invoke-RestMethod "$phoneApi/api/health" -TimeoutSec 10
if ($pcAfter.stats.tracked_words -ne $phoneAfter.stats.tracked_words -or $pcAfter.stats.packs -ne $phoneAfter.stats.packs) { throw '同步已提交，但两端概览仍不一致；请保留备份目录并把错误信息发给我。' }
Write-Host 'USB 双端同步完成。'
Write-Host "备份目录：$backupDir"
Write-Host "评级事件并集：$(@($merged.events).Count)；文章任务：$(@($merged.study_packs).Count)；词库任务：$(@($merged.vocabulary_tasks).Count)"
Write-Host "离线音频队列：$audioQueuesSynced 个；本次新增 WAV：$audioObjectsSent 个（只增量传输）。"
Write-Host "新增文章：$articleSyncAdded 篇；忽略非双语文章或超限文件：$articleSyncSkipped 个。"
if ($audioFailures.Count -gt 0) { Write-Warning ("音频有 {0} 项失败；进度同步已完成。请按队列提示重试。" -f $audioFailures.Count) }
if ($articleSyncFailures.Count -gt 0) { Write-Warning ("文章有 {0} 项失败；学习记录同步已完成。可重新运行本脚本补传。" -f $articleSyncFailures.Count); foreach ($failure in $articleSyncFailures) { Write-Warning $failure } }
Write-Host "手机与电脑统计一致：单词 $($pcAfter.stats.tracked_words)，文章学习包 $($pcAfter.stats.packs)。"
Write-Host '同步只走 USB/本机端口，不使用互联网。'
