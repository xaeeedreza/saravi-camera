# Optional one-shot script to install portable JDK 17 + Android Command-Line Tools + Gradle on F:\ (keeps C:\ clean!)
# Run ONLY when you explicitly want local APK builds instead of GitHub Actions.
$ErrorActionPreference = 'Stop'

$Root = "F:\SaraviAndroidToolchain"
$JdkDir = "$Root\jdk17"
$SdkDir = "$Root\sdk"
$GradleCache = "$Root\gradle-cache"
$ProjectDir = "C:\Users\saeedsaraparseparies\.gemini\antigravity\scratch\saravi-camera"

New-Item -ItemType Directory -Force -Path $Root, $JdkDir, $SdkDir, $GradleCache | Out-Null

$env:JAVA_HOME = (Get-ChildItem $JdkDir -Directory | Select-Object -First 1).FullName
if (-not $env:JAVA_HOME) {
    $jdkZip = "$Root\temurin17.zip"
    Write-Host "Downloading Eclipse Temurin JDK 17..."
    curl.exe -L -o $jdkZip "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse"
    Expand-Archive -Path $jdkZip -DestinationPath $JdkDir -Force
    Remove-Item $jdkZip -Force
    $env:JAVA_HOME = (Get-ChildItem $JdkDir -Directory | Select-Object -First 1).FullName
}

$cmdlineBin = "$SdkDir\cmdline-tools\latest\bin\sdkmanager.bat"
if (-not (Test-Path $cmdlineBin)) {
    $sdkZip = "$Root\cmdlinetools.zip"
    Write-Host "Downloading Android Command-Line Tools..."
    curl.exe -L -o $sdkZip "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip"
    Expand-Archive -Path $sdkZip -DestinationPath "$SdkDir\cmdline-tools-tmp" -Force
    New-Item -ItemType Directory -Force -Path "$SdkDir\cmdline-tools" | Out-Null
    Move-Item "$SdkDir\cmdline-tools-tmp\cmdline-tools" "$SdkDir\cmdline-tools\latest" -Force
    Remove-Item "$SdkDir\cmdline-tools-tmp", $sdkZip -Recurse -Force
}

$env:ANDROID_HOME = $SdkDir
$env:ANDROID_SDK_ROOT = $SdkDir
$env:GRADLE_USER_HOME = $GradleCache
$env:PATH = "$env:JAVA_HOME\bin;$SdkDir\cmdline-tools\latest\bin;$SdkDir\platform-tools;$env:PATH"

"y`ny`ny`ny`ny`ny`n" | & $cmdlineBin --licenses | Out-Null
& $cmdlineBin "platforms;android-35" "build-tools;35.0.0" "platform-tools"

$GradleDir = "$Root\gradle"
$GradleBin = "$GradleDir\gradle-8.10.2\bin\gradle.bat"
if (-not (Test-Path $GradleBin)) {
    $gZip = "$Root\gradle-8.10.2-bin.zip"
    curl.exe -L -o $gZip "https://services.gradle.org/distributions/gradle-8.10.2-bin.zip"
    Expand-Archive -Path $gZip -DestinationPath $GradleDir -Force
    Remove-Item $gZip -Force
}

Push-Location $ProjectDir
"sdk.dir=$($SdkDir -replace '\\','\\')" | Set-Content -Path "local.properties" -Encoding ASCII
& $GradleBin assembleDebug --stacktrace
Pop-Location

Write-Host "APK output: $ProjectDir\app\build\outputs\apk\debug\app-debug.apk"
