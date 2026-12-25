# Builds the release APK and signs it with the permanent key, so that it installs over the previous version.
# Needs Android Studio with an SDK. The key is not in the repository: it lives in the "keys" folder next to
# the main checkout, and is backed up separately.
# Run it in Worktrees\<task>: the APK goes to Artifacts\<task>, together with latest.json.
# The commit has to carry the tag of the release. Order: push the tag, publish the APK as a release of that tag,
# check that it downloads, and only then commit latest.json to main: installed apps read it from there.
#   .\scripts\build-release.ps1 [-Out folder]
param([string]$Out)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$git = git -C $root rev-parse --path-format=absolute --git-common-dir
if ($LASTEXITCODE) { throw 'Not a git checkout' }
$project = Split-Path (Split-Path $git)
$keys = "$project\keys"
if (-not $Out) {
    if ((Split-Path $root) -ne "$project\Worktrees") { throw "Run this in $project\Worktrees\<task>, or give -Out" }
    $Out = "$project\Artifacts\$(Split-Path $root -Leaf)"
}
foreach ($f in 'shelter.jks', 'shelter-password.txt', 'old-debug.keystore', 'old-to-new.lineage') {
    if (-not (Test-Path "$keys\$f")) { throw "Missing $keys\$f. Restore it from the backup, do not create a new key." }
}
if (git -C $root status --porcelain) { throw 'Commit your changes first: the version number comes from the commit.' }

$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr" }
$env:ANDROID_HOME = $sdk
$java = "$env:JAVA_HOME\bin\java.exe"
$apksigner = "$sdk\build-tools\35.0.0\lib\apksigner.jar"

Push-Location $root
try {
    & .\gradlew.bat --no-daemon --console=plain assembleRelease
    if ($LASTEXITCODE) { throw "Gradle failed: $LASTEXITCODE" }
} finally { Pop-Location }

$name = git -C $root describe --tags
$code = [long](git -C $root log -1 --format=%ct)
New-Item -ItemType Directory -Force $Out | Out-Null
$apk = "$Out\Shelter-work-tab-$name.apk"
# The lineage proves that the new key replaces the debug key of the first builds, so phones that
# still have such a build accept the update too.
& $java -jar $apksigner sign --ks "$keys\old-debug.keystore" --ks-pass pass:android `
    --next-signer --ks "$keys\shelter.jks" --ks-pass "file:$keys\shelter-password.txt" `
    --lineage "$keys\old-to-new.lineage" --out $apk "$root\app\build\outputs\apk\release\app-release-unsigned.apk"
if ($LASTEXITCODE) { throw "Signing failed: $LASTEXITCODE" }
Remove-Item "$apk.idsig" -ErrorAction SilentlyContinue
& $java -jar $apksigner verify $apk
if ($LASTEXITCODE) { throw 'Signature check failed' }
$sum = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLower()
$file = Split-Path $apk -Leaf
[IO.File]::WriteAllText("$Out\latest.json", @"
{
  "version": "$name",
  "versionCode": $code,
  "url": "https://github.com/MIXANIZM/Shelter/releases/download/$name/$file",
  "sha256": "$sum"
}
"@.Replace("`r`n", "`n") + "`n")
"Ready: $apk"
