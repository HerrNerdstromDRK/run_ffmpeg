<#
.SYNOPSIS
    Updates whisper.cpp, the speech recognition program used by WhisperCPP.java, to the newest NVIDIA (CUDA) build.

.DESCRIPTION
    Run it from Eclipse (Run > External Tools > Update whisper.cpp) or from PowerShell. What it does:
      1. Asks GitHub for the newest whisper.cpp release that has a 64-bit Windows CUDA build. Stops if it is installed already.
      2. Downloads it and compares its SHA-256 checksum with the one that GitHub publishes.
      3. Transcribes tools\whisper_test.wav with it, on the graphics card, and checks the words.
      4. Only then replaces the "bin" folder. The old version is kept as "bin_previous".
    If any step fails, the installed version is left as it was.

    The NVIDIA libraries are part of the download. The speech models in the "models" folder are never changed.

.PARAMETER Rollback
    Swap "bin" and "bin_previous", to return to the version before the last update. Run it again to undo that.

.PARAMETER InstallFolder
    The folder that contains "bin" and "models". Must match the paths in Common.java.

.PARAMETER ModelFile
    The speech model to test with. Defaults to the one that the workflow uses.

.PARAMETER VadModelFile
    The speech detection model to test with. Defaults to the one that the workflow uses.

.PARAMETER ReleasesUrl
    Where to look for releases. Only changed for testing this script.
#>
param(
    [switch] $Rollback,
    [string] $InstallFolder = 'C:\AI Models\LLM\whisper.cpp',
    [string] $ModelFile = (Join-Path $InstallFolder 'models\ggml-large-v3.bin'),
    [string] $VadModelFile = (Join-Path $InstallFolder 'models\ggml-silero-v6.2.0.bin'),
    [string] $ReleasesUrl = 'https://api.github.com/repos/ggml-org/whisper.cpp/releases?per_page=30'
)

$ErrorActionPreference = 'Stop'
# The progress bar is unreadable in the Eclipse console, and makes Windows PowerShell much slower.
$ProgressPreference = 'SilentlyContinue'

$binFolder = Join-Path $InstallFolder 'bin'
$previousFolder = Join-Path $InstallFolder 'bin_previous'
# Everything is prepared here first. It is on the same drive as bin, so putting the new version in place is only a rename.
$workFolder = Join-Path $InstallFolder 'update_work'
# Records which download is in a bin folder, because the program's own version number does not identify the build.
$releaseFileName = 'installed_release.txt'
$testAudioFile = Join-Path $PSScriptRoot 'whisper_test.wav'

# Return the description of the release in a bin folder, or '(unknown)'.
function Get-InstalledRelease( [string] $Folder )
{
    $releaseFile = Join-Path $Folder $releaseFileName
    if( Test-Path -LiteralPath $releaseFile ) { return (Get-Content -LiteralPath $releaseFile -TotalCount 1).Trim() }
    return '(unknown)'
}

# Windows cannot replace a program that is running, and a transcription in progress must not lose its program.
function Assert-NotRunning
{
    if( Get-Process -Name 'whisper-cli' -ErrorAction SilentlyContinue )
    {
        throw 'whisper.cpp is transcribing right now. Try again when it has finished.'
    }
}

# Rename a folder. Folders are only ever renamed here, never merged or copied over each other.
function Rename-Folder( [string] $From, [string] $To )
{
    if( Test-Path -LiteralPath $To ) { throw "Unable to rename '$From': '$To' already exists." }
    [System.IO.Directory]::Move( $From, $To )
}

# Find the newest release with a 64-bit Windows CUDA build. The Windows files are not always attached to the release marked
# "latest", and their names have changed over time, so look through the recent releases for a matching name.
function Find-NewestBuild
{
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
    $releases = Invoke-RestMethod -Uri $ReleasesUrl -UseBasicParsing -TimeoutSec 60 -Headers @{ 'User-Agent' = 'whisper-cpp-updater' }
    foreach( $release in ($releases | Sort-Object { [datetime] $_.published_at } -Descending) )
    {
        $builds = @( foreach( $asset in $release.assets )
        {
            # For example whisper-bin-win-cuda-12.4.0-x64.zip or whisper-cublas-12.4.0-bin-x64.zip
            if( $asset.name -match '^whisper-.*(cuda|cublas)-(?<cuda>\d+\.\d+(\.\d+)?)-.*x64\.zip$' )
            {
                [pscustomobject]@{
                    Name = "$($release.tag_name) $($asset.name)"
                    CudaVersion = [version] $Matches[ 'cuda' ]
                    Published = ([datetime] $release.published_at).ToString( 'yyyy-MM-dd' )
                    Url = $asset.browser_download_url
                    Size = $asset.size
                    Digest = $asset.digest
                }
            }
        } )
        # The newest CUDA version supports the newest graphics cards.
        if( $builds.Count -gt 0 ) { return ($builds | Sort-Object CudaVersion -Descending)[ 0 ] }
    }
    throw 'No recent whisper.cpp release has a 64-bit Windows CUDA build. The file names may have changed; see Find-NewestBuild.'
}

# Download a file, reporting progress. Fails if the connection is lost, or stays (almost) silent for a minute.
function Save-Download( [string] $Url, [string] $File, [long] $Size )
{
    # Start-Process does not quote arguments by itself, so quote everything that may contain a space.
    $curlArguments = "--fail --location --silent --show-error --retry 5 --speed-limit 1000 --speed-time 60 --output `"$File`" `"$Url`""
    $curl = Start-Process -FilePath "$env:SystemRoot\System32\curl.exe" -ArgumentList $curlArguments -NoNewWindow -PassThru
    # Windows PowerShell only makes ExitCode available later if the handle was read while the process existed.
    $null = $curl.Handle
    while( -not $curl.WaitForExit( 15000 ) )
    {
        if( Test-Path -LiteralPath $File )
        {
            Write-Host ('  {0:N0} of {1:N0} MB' -f ((Get-Item -LiteralPath $File).Length / 1MB), ($Size / 1MB))
        }
    }
    if( $curl.ExitCode -ne 0 ) { throw "The download failed (curl exit code $($curl.ExitCode))." }
}

# The test needs room for the model beside whatever else is on the graphics card. Check before downloading anything.
function Assert-EnoughGraphicsMemory
{
    $neededMB = [int] ((Get-Item -LiteralPath $ModelFile).Length / 1MB * 1.6)
    $freeMB = [int] (& nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits | Select-Object -First 1)
    if( $freeMB -lt $neededMB )
    {
        throw "The test needs about $neededMB MB of free graphics memory, but only $freeMB MB is free. Try again when the workflow (llama-server) is not running."
    }
}

# Transcribe the test audio with the program in the given folder, using the same options as WhisperCPP.java.
function Test-Build( [string] $Folder )
{
    $outputName = Join-Path $workFolder 'test'
    $whisperArguments = @( '--model', $ModelFile, '--language', 'en', '--max-context', '0',
        '--vad', '--vad-model', $VadModelFile, '--output-srt', '--output-file', $outputName, '--file', $testAudioFile )

    # whisper.cpp logs to stderr. Under 'Stop', Windows PowerShell would treat the first such line as a failure.
    $ErrorActionPreference = 'Continue'
    $log = (& (Join-Path $Folder 'whisper-cli.exe') @whisperArguments 2>&1 | ForEach-Object { "$_" }) -join "`n"
    $exitCode = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'

    $problem = $null
    if( $exitCode -ne 0 ) { $problem = "it failed with exit code $exitCode" }
    elseif( -not (Test-Path -LiteralPath "$outputName.srt") ) { $problem = 'it did not create an .srt file' }
    else
    {
        $text = (Get-Content -LiteralPath "$outputName.srt" -Raw) -replace '\s+', ' '
        if( ($text -notmatch 'quick brown fox') -or ($text -notmatch 'railway station') ) { $problem = "it heard the wrong words: $text" }
        # Without this check, a build that does not support the graphics card would pass, but run many times slower.
        elseif( $log -notmatch 'using CUDA\d+ backend' ) { $problem = 'it did not use the graphics card' }
    }
    if( $problem )
    {
        Write-Host $log
        throw "The new version did not pass the test: $problem. Its output is above."
    }
}

$exitCode = 0
try
{
    if( -not (Test-Path -LiteralPath $InstallFolder) ) { throw "Folder not found: $InstallFolder" }

    if( $Rollback )
    {
        if( -not (Test-Path -LiteralPath $previousFolder) ) { throw 'There is no previous version to go back to.' }
        Assert-NotRunning
        $swapFolder = Join-Path $InstallFolder 'bin_swap'
        Rename-Folder $binFolder $swapFolder
        try { Rename-Folder $previousFolder $binFolder }
        catch { Rename-Folder $swapFolder $binFolder ; throw }
        Rename-Folder $swapFolder $previousFolder
        Write-Host "Went back to: $(Get-InstalledRelease $binFolder)"
        Write-Host "Kept as the previous version: $(Get-InstalledRelease $previousFolder)"
    }
    else
    {
        $installed = Get-InstalledRelease $binFolder
        $newest = Find-NewestBuild
        Write-Host "Installed: $installed"
        Write-Host "Newest:    $($newest.Name) ($($newest.Published))"

        if( $installed -eq $newest.Name )
        {
            Write-Host 'whisper.cpp is up to date.'
        }
        else
        {
            foreach( $file in $ModelFile, $VadModelFile, $testAudioFile )
            {
                if( -not (Test-Path -LiteralPath $file) ) { throw "File not found: $file" }
            }
            if( $newest.Digest -notmatch '^sha256:[0-9a-f]{64}$' ) { throw 'GitHub lists no checksum for this download, so it cannot be verified.' }
            Assert-NotRunning
            Assert-EnoughGraphicsMemory

            # Left behind only if an earlier update was interrupted.
            if( Test-Path -LiteralPath $workFolder ) { Remove-Item -LiteralPath $workFolder -Recurse -Force }
            New-Item -ItemType Directory -Path $workFolder | Out-Null

            Write-Host "Downloading $([math]::Round( $newest.Size / 1MB )) MB. This can take from a few minutes to an hour, depending on GitHub..."
            $zipFile = Join-Path $workFolder 'whisper.zip'
            Save-Download $newest.Url $zipFile $newest.Size

            Write-Host 'Verifying the checksum...'
            $actualDigest = 'sha256:' + (Get-FileHash -LiteralPath $zipFile -Algorithm SHA256).Hash.ToLower()
            if( $actualDigest -ne $newest.Digest ) { throw 'The checksum does not match, so the download is damaged or was altered.' }

            Write-Host 'Extracting...'
            Add-Type -AssemblyName System.IO.Compression.FileSystem
            $extractFolder = Join-Path $workFolder 'extracted'
            [System.IO.Compression.ZipFile]::ExtractToDirectory( $zipFile, $extractFolder )
            # The files are inside a subfolder of the .zip, currently named Release.
            $program = Get-ChildItem -LiteralPath $extractFolder -Recurse -File -Filter 'whisper-cli.exe' | Select-Object -First 1
            if( -not $program ) { throw 'The download does not contain whisper-cli.exe.' }
            $newFolder = $program.DirectoryName
            Set-Content -LiteralPath (Join-Path $newFolder $releaseFileName) -Value $newest.Name -Encoding ASCII

            Write-Host 'Testing it on the graphics card. The first run of a new version can take a minute...'
            Test-Build $newFolder

            Assert-NotRunning
            if( Test-Path -LiteralPath $binFolder )
            {
                if( Test-Path -LiteralPath $previousFolder ) { Remove-Item -LiteralPath $previousFolder -Recurse -Force }
                Rename-Folder $binFolder $previousFolder
            }
            try { Rename-Folder $newFolder $binFolder }
            catch
            {
                if( (Test-Path -LiteralPath $previousFolder) -and -not (Test-Path -LiteralPath $binFolder) ) { Rename-Folder $previousFolder $binFolder }
                throw
            }
            Write-Host "Updated whisper.cpp to: $($newest.Name)"
            if( Test-Path -LiteralPath $previousFolder ) { Write-Host 'The old version is in bin_previous. Use the rollback option to return to it.' }
        }
    }
}
catch
{
    Write-Host "FAILED: $($_.Exception.Message)"
    if( -not $Rollback ) { Write-Host "The installed version was not changed: $(Get-InstalledRelease $binFolder)" }
    $exitCode = 1
}
finally
{
    if( Test-Path -LiteralPath $workFolder ) { Remove-Item -LiteralPath $workFolder -Recurse -Force -ErrorAction SilentlyContinue }
}
exit $exitCode
