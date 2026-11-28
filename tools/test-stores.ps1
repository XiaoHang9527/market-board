param(
    [Parameter(Mandatory = $true)][string]$Device,
    [Parameter(Mandatory = $true)][string]$SampleVideo,
    [switch]$VideoOnly,
    [ValidateSet("debug", "release")][string]$BuildType = "debug"
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$sdk = $env:ANDROID_HOME
if (!$sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (!$sdk -or !$env:JAVA_HOME) { throw 'Set JAVA_HOME and ANDROID_HOME before running the device tests.' }
$adb = Join-Path $sdk 'platform-tools\adb.exe'
$android = Join-Path $sdk 'platforms\android-35\android.jar'
$d8 = Join-Path $sdk 'build-tools\35.0.0\d8.bat'
foreach ($tool in @($adb, $android, $d8)) {
    if (!(Test-Path -LiteralPath $tool -PathType Leaf)) { throw "Missing SDK component: $tool" }
}
$sample = (Resolve-Path -LiteralPath $SampleVideo).Path
$nonce = [guid]::NewGuid().ToString('N')
$work = Join-Path $root "build\store-regression-$nonce"
$classes = Join-Path $work 'classes'
$remote = "/data/local/tmp/market-board-stores-$nonce"
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$buildTitle = $BuildType.Substring(0, 1).ToUpperInvariant() + $BuildType.Substring(1)
$app = Join-Path $root "app\build\intermediates\javac\$BuildType\compile$($buildTitle)JavaWithJavac\classes"
$apk = Join-Path $root "app\build\outputs\apk\$BuildType\app-$BuildType.apk"
if (!(Test-Path -LiteralPath $apk) -or !(Test-Path -LiteralPath $app)) {
    throw 'Build the selected APK before running the store tests.'
}

function Assert-Exit([string]$Step) {
    if ($LASTEXITCODE -ne 0) { throw "$Step failed ($LASTEXITCODE)" }
}

& (Join-Path $env:JAVA_HOME 'bin\javac.exe') --release 8 -encoding UTF-8 -cp "$android;$app" -d $classes (Join-Path $PSScriptRoot 'tests\StoreRegression.java')
Assert-Exit 'Java compilation'
$compiled = @(Get-ChildItem -LiteralPath $classes -Recurse -Filter '*.class' | ForEach-Object FullName)
& $d8 --min-api 21 --lib $android --classpath $app --output $work @compiled
Assert-Exit 'DEX compilation'

& $adb -s $Device shell mkdir $remote
Assert-Exit 'Create test directory'
try {
    & $adb -s $Device push (Join-Path $work 'classes.dex') "$remote/tests.dex"
    Assert-Exit 'Copy test code'
    & $adb -s $Device push $sample "$remote/sample.mp4"
    Assert-Exit 'Copy sample video'
    # Reuse the installed APK when it is the same build. The APK supplies the app's
    # runtime dependencies, including Media3, to the isolated regression process.
    $installedLine = & $adb -s $Device shell pm path cn.marketboard.tv | Where-Object { $_ -match '^package:/\S+/base\.apk\s*$' } | Select-Object -First 1
    $deviceApk = if ($installedLine) { $installedLine.Trim().Substring('package:'.Length) }
    $apkHash = (Get-FileHash -LiteralPath $apk -Algorithm SHA1).Hash.ToLowerInvariant()
    $deviceHash = if ($deviceApk) { & $adb -s $Device shell sha1sum $deviceApk 2>$null }
    if (!$deviceHash -or $deviceHash -notmatch "^$apkHash\s") {
        $deviceApk = "$remote/app.apk"
        & $adb -s $Device push $apk $deviceApk
        Assert-Exit 'Copy application classes'
    }
    $testMode = if ($VideoOnly) { " video" } else { "" }
    $testOutput = & $adb -s $Device shell "CLASSPATH=$remote/tests.dex:$deviceApk app_process /system/bin cn.marketboard.tv.StoreRegression $remote$testMode"
    $testOutput
    Assert-Exit 'Store regression'
    if (!($testOutput -match '^PASS: .*video recovery')) { throw 'Store regression did not reach its success marker.' }
} finally {
    if ($remote -cmatch '^/data/local/tmp/market-board-stores-[a-f0-9]{32}$') {
        & $adb -s $Device shell "rm -r $remote"
    }
}
