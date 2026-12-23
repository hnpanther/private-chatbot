# Shared by backup.ps1 and restore.ps1. Reads backup.env and runs the PostgreSQL tools.
# This file is ASCII only, because Windows PowerShell 5.1 reads scripts without a BOM in the system code page.
Set-StrictMode -Version 2
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem

# The file is read line by line and never executed.
function Read-Settings([string]$File) {
    if (!(Test-Path -LiteralPath $File -PathType Leaf)) {
        throw "Settings file not found: $File. Copy backup.env.example to backup.env first."
    }
    $s = @{ DB_CONTAINER=''; DB_NAME=''; DB_USER=''; DB_HOST='127.0.0.1'; DB_PORT='5432'; PG_BIN=''
            DATA_DIR=''; CONFIG_FILE=''; BACKUP_DIR=''; COPY_TO=''; KEEP_DAYS='14' }
    foreach ($line in [IO.File]::ReadAllLines($File)) {
        if ($line -match '^\s*(#|$)') { continue }
        if ($line -cnotmatch '^([A-Z_]+)=(.*)$') { throw "Invalid line in ${File}: $line" }
        if (!$s.ContainsKey($Matches[1])) { throw "Unknown setting in ${File}: $($Matches[1])" }
        $s[$Matches[1]] = $Matches[2].Trim()
    }
    # These values become part of a command line.
    foreach ($key in 'DB_NAME','DB_USER') {
        if ($s[$key] -notmatch '^[A-Za-z0-9_][A-Za-z0-9_.-]*$') { throw "$key is empty or has unsupported characters" }
    }
    if ($s.DB_CONTAINER -notmatch '^([A-Za-z0-9][A-Za-z0-9_.-]*)?$') { throw 'Invalid DB_CONTAINER' }
    if ($s.DB_HOST -notmatch '^[A-Za-z0-9.:-]+$' -or $s.DB_PORT -notmatch '^\d+$') { throw 'Invalid DB_HOST or DB_PORT' }
    return $s
}

# Runs a PostgreSQL tool in the container, or on this machine when DB_CONTAINER is empty.
function Invoke-Pg($Settings, [string]$Tool, [string]$Arguments, [string]$InFile, [string]$OutFile) {
    if ($Settings.DB_CONTAINER) {
        return Invoke-Program 'docker.exe' "exec -i $($Settings.DB_CONTAINER) $Tool -U $($Settings.DB_USER) $Arguments" $InFile $OutFile
    }
    $exe = if ($Settings.PG_BIN) { Join-Path $Settings.PG_BIN "$Tool.exe" } else { "$Tool.exe" }
    return Invoke-Program $exe "-h $($Settings.DB_HOST) -p $($Settings.DB_PORT) -U $($Settings.DB_USER) -w $Arguments" $InFile $OutFile
}

# Runs a program and returns its text output. Files are copied as bytes, because the redirection of Windows
# PowerShell 5.1 would damage a database dump.
function Invoke-Program([string]$Exe, [string]$Arguments, [string]$InFile, [string]$OutFile) {
    $info = New-Object Diagnostics.ProcessStartInfo
    $info.FileName = $Exe
    $info.Arguments = $Arguments
    $info.UseShellExecute = $false
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    # In a UTF-8 console, .NET would send a byte order mark first and pg_restore would reject the dump.
    # Without a console the setting fails, and is not needed.
    $encoding = [Console]::InputEncoding
    try { [Console]::InputEncoding = [Text.Encoding]::ASCII } catch { Write-Verbose "No console: $_" }
    $process = [Diagnostics.Process]::Start($info)
    $stdin = $process.StandardInput
    try { [Console]::InputEncoding = $encoding } catch { Write-Verbose "No console: $_" }
    $target = if ($OutFile) { [IO.File]::Create($OutFile) } else { New-Object IO.MemoryStream }
    try {
        # Both outputs are read while the input is written. A full pipe would otherwise block the tool.
        $errors = $process.StandardError.ReadToEndAsync()
        $copy = $process.StandardOutput.BaseStream.CopyToAsync($target)
        $broken = $null
        try {
            if ($InFile) {
                $source = [IO.File]::OpenRead($InFile)
                try { $source.CopyTo($stdin.BaseStream) } finally { $source.Dispose() }
            }
            $stdin.Close()
        } catch { $broken = $_ }
        $copy.Wait()
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw "$([IO.Path]::GetFileName($Exe)) failed: $($errors.Result.Trim())" }
        # A program that succeeded may stop reading early, for example when it only lists the contents.
        if ($broken) { Write-Verbose "Input was not read to the end: $broken" }
        if (!$OutFile) { return [Text.Encoding]::UTF8.GetString($target.ToArray()).Trim() }
    } finally {
        $target.Dispose()
        $process.Dispose()
    }
}

# Stores all files except "tmp" in a zip file. The tar of Windows is not used, because it crashes on Persian names.
function Save-Folder([string]$Folder, [string]$Archive) {
    $zip = [IO.Compression.ZipFile]::Open($Archive, 'Create')
    try {
        foreach ($path in [IO.Directory]::EnumerateFiles($Folder, '*', 'AllDirectories')) {
            $name = $path.Substring($Folder.Length + 1).Replace('\', '/')
            if ($name.StartsWith('tmp/')) { continue }
            # A user may delete a file meanwhile. Such a file is skipped, any other error stops the backup.
            try { $source = New-Object IO.FileStream($path, 'Open', 'Read', 'ReadWrite, Delete') }
            catch { if (Test-Path -LiteralPath $path) { throw }; continue }
            try {
                # Documents are mostly compressed already, so speed matters more than size.
                $entry = $zip.CreateEntry($name, 'Fastest')
                $entry.LastWriteTime = [IO.File]::GetLastWriteTime($path)
                $target = $entry.Open()
                try { $source.CopyTo($target) } finally { $target.Dispose() }
            } finally { $source.Dispose() }
        }
    } finally { $zip.Dispose() }
}

# Compares every file of a backup with its checksum. The format is the one of sha256sum on Linux.
function Test-Checksums([string]$Folder) {
    foreach ($line in [IO.File]::ReadAllLines((Join-Path $Folder 'SHA256SUMS'))) {
        if ($line -notmatch '^([0-9a-f]{64}) [ *]([A-Za-z.]+)$') { throw "Invalid SHA256SUMS in $Folder" }
        $expected = $Matches[1]
        $name = $Matches[2]
        if ((Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $Folder $name)).Hash -ne $expected) {
            throw "Damaged file: $(Join-Path $Folder $name)"
        }
    }
}
