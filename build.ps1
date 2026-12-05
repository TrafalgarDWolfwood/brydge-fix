#Requires -Version 7.0
param(
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

if (-not $AndroidSdk) { throw 'Set ANDROID_HOME or pass -AndroidSdk.' }
if (-not $JavaHome) { throw 'Set JAVA_HOME or pass -JavaHome.' }

$nativeSuffix = if ($IsWindows) { '.exe' } else { '' }
$toolsDir = Join-Path $AndroidSdk 'build-tools/36.0.0'
$androidJar = Join-Path $AndroidSdk 'platforms/android-37.0/android.jar'
$d8Jar = Join-Path $toolsDir 'lib/d8.jar'
$aapt2 = Join-Path $toolsDir "aapt2$nativeSuffix"
$zipalign = Join-Path $toolsDir "zipalign$nativeSuffix"
$java = Join-Path $JavaHome "bin/java$nativeSuffix"
$javac = Join-Path $JavaHome "bin/javac$nativeSuffix"

foreach ($path in @($androidJar, $d8Jar, $aapt2, $zipalign, $java, $javac)) {
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Missing build tool or SDK file: $path" }
}

$sourceDir = Join-Path $PSScriptRoot 'app/src/main'
$buildDir = Join-Path $PSScriptRoot 'build'
$null = New-Item -ItemType Directory -Force $buildDir
$dependencies = Join-Path $buildDir 'dependencies'
$null = New-Item -ItemType Directory -Force $dependencies
$scratch = [IO.Path]::GetFullPath((Join-Path $buildDir ([guid]::NewGuid().ToString())))
$classes = Join-Path $scratch 'classes'
$dexDir = Join-Path $scratch 'dex'
$generated = Join-Path $scratch 'generated'
$null = New-Item -ItemType Directory $scratch, $classes, $dexDir, $generated

try {
    $shizukuVersion = '13.1.5'
    $repository = 'https://repo.maven.apache.org/maven2/dev/rikka/shizuku'
    $dependencyJars = foreach ($name in @('aidl', 'api', 'provider', 'shared')) {
        $archive = Join-Path $dependencies "$name-$shizukuVersion.aar"
        if (-not (Test-Path -LiteralPath $archive)) {
            $download = Join-Path $scratch "$name.aar"
            Invoke-WebRequest "$repository/$name/$shizukuVersion/$name-$shizukuVersion.aar" -OutFile $download -TimeoutSec 60
            Move-Item -LiteralPath $download -Destination $archive
        }
        $jar = Join-Path $scratch "$name.jar"
        $aar = [IO.Compression.ZipFile]::OpenRead($archive)
        try {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($aar.GetEntry('classes.jar'), $jar)
        } finally {
            $aar.Dispose()
        }
        $jar
    }

    $compiledResources = Join-Path $scratch 'resources.zip'
    $baseApk = Join-Path $scratch 'base.apk'
    & $aapt2 compile --dir (Join-Path $sourceDir 'res') -o $compiledResources
    & $aapt2 link -o $baseApk -I $androidJar --manifest (Join-Path $sourceDir 'AndroidManifest.xml') --java $generated $compiledResources
    $annotations = Join-Path $dependencies 'annotation-1.3.0.jar'
    if (-not (Test-Path -LiteralPath $annotations)) {
        $download = Join-Path $scratch 'annotation.jar'
        Invoke-WebRequest 'https://dl.google.com/dl/android/maven2/androidx/annotation/annotation/1.3.0/annotation-1.3.0.jar' -OutFile $download -TimeoutSec 60
        Move-Item -LiteralPath $download -Destination $annotations
    }
    $classPath = (@($androidJar, $annotations) + $dependencyJars) -join [IO.Path]::PathSeparator
    $sources = (Get-ChildItem (Join-Path $sourceDir 'java'), $generated -Recurse -Filter '*.java' -File).FullName
    & $javac --release 17 -classpath $classPath -d $classes @sources

    $classFiles = (Get-ChildItem $classes -Recurse -Filter '*.class' -File).FullName
    & $java -cp $d8Jar com.android.tools.r8.D8 --min-api 34 --lib $androidJar --classpath $annotations --output $dexDir @classFiles @dependencyJars
    $apk = [IO.Compression.ZipFile]::Open($baseApk, [IO.Compression.ZipArchiveMode]::Update)
    try {
        foreach ($dex in Get-ChildItem $dexDir -Filter 'classes*.dex' -File) {
            $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($apk, $dex.FullName, $dex.Name)
        }
    } finally {
        $apk.Dispose()
    }
    $outputApk = Join-Path $buildDir 'Brydge-Fix-unsigned.apk'
    & $zipalign -f 4 $baseApk $outputApk
    Write-Output $outputApk
} finally {
    if ([IO.Path]::GetDirectoryName($scratch) -eq [IO.Path]::GetFullPath($buildDir)) {
        Remove-Item -LiteralPath $scratch -Recurse
    }
}
