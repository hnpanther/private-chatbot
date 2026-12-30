# Backs up the database and the files of the chatbot into one folder. The application keeps running.
# Usage: powershell -ExecutionPolicy Bypass -File backup.ps1 [settings file]
# The default settings file is backup.env beside this script. See README.md.
param([string]$SettingsFile = (Join-Path $PSScriptRoot 'backup.env'))
. (Join-Path $PSScriptRoot 'common.ps1')

$log = $null
$lock = $null
# Each run also writes to backup.log, because a scheduled task has no window.
function Write-Step([string]$Text) {
    Write-Output $Text
    if ($log) { Add-Content -LiteralPath $log -Encoding UTF8 -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $Text" }
}

try {
    $s = Read-Settings $SettingsFile
    if (!$s.BACKUP_DIR -or ![IO.Path]::IsPathRooted($s.BACKUP_DIR)) { throw 'BACKUP_DIR must be a full path' }
    $root = [IO.Directory]::CreateDirectory($s.BACKUP_DIR).FullName.TrimEnd('\')
    $log = Join-Path $root 'backup.log'
    if (!$s.DATA_DIR -or !(Test-Path -LiteralPath $s.DATA_DIR -PathType Container)) { throw "DATA_DIR not found: $($s.DATA_DIR)" }
    if ($s.KEEP_DAYS -notmatch '^\d{1,4}$') { throw 'KEEP_DAYS must be a number' }
    if ($s.CONFIG_FILE -and !(Test-Path -LiteralPath $s.CONFIG_FILE -PathType Leaf)) { throw "CONFIG_FILE not found: $($s.CONFIG_FILE)" }
    # The second place must already exist. Otherwise a missing share would go unnoticed.
    if ($s.COPY_TO -and !(Test-Path -LiteralPath $s.COPY_TO -PathType Container)) { throw "COPY_TO not found: $($s.COPY_TO)" }
    $data = (Get-Item -LiteralPath $s.DATA_DIR).FullName.TrimEnd('\')
    if ("$root\".StartsWith("$data\", [StringComparison]::OrdinalIgnoreCase)) { throw 'BACKUP_DIR must be outside DATA_DIR' }
    try { $lock = [IO.File]::Open((Join-Path $root '.lock'), 'OpenOrCreate', 'ReadWrite', 'None') }
    catch { throw 'Another backup is running' }

    # The folder gets its final name only after all checks, so a folder without ".partial" is always complete.
    $id = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ', [Globalization.CultureInfo]::InvariantCulture)
    $work = Join-Path $root "$id.partial"
    $null = New-Item -ItemType Directory -Path $work
    $files = @('db.dump', 'data.zip')

    # The database comes first. Every file it refers to is then still on disk when the files are read.
    Write-Step 'Saving the database ...'
    Invoke-Pg $s 'pg_dump' "-Fc -d $($s.DB_NAME)" '' "$work\db.dump"
    $null = Invoke-Pg $s 'pg_restore' '--list' "$work\db.dump" ''

    Write-Step 'Saving the files ...'
    Save-Folder $data "$work\data.zip"
    [IO.Compression.ZipFile]::OpenRead("$work\data.zip").Dispose()

    if ($s.CONFIG_FILE) {
        Copy-Item -LiteralPath $s.CONFIG_FILE -Destination "$work\app.env"
        $files += 'app.env'
    }
    $sums = foreach ($file in $files) { (Get-FileHash -Algorithm SHA256 -LiteralPath "$work\$file").Hash.ToLowerInvariant() + "  $file`n" }
    [IO.File]::WriteAllText("$work\SHA256SUMS", (-join $sums), [Text.Encoding]::ASCII)
    Rename-Item -LiteralPath $work -NewName $id
    Write-Step "Backup complete: $root\$id"

    $places = @($root)
    if ($s.COPY_TO) {
        $second = (Get-Item -LiteralPath $s.COPY_TO).FullName.TrimEnd('\')
        $places += $second
        $null = New-Item -ItemType Directory -Path "$second\$id.partial"
        Get-ChildItem -LiteralPath "$root\$id" | Copy-Item -Destination "$second\$id.partial"
        Test-Checksums "$second\$id.partial"
        Rename-Item -LiteralPath "$second\$id.partial" -NewName $id
        Write-Step "Second copy complete: $second\$id"
    }

    # Deletes old backups ONLY when every entry in the folder belongs to our known backup inventory (A38).
    $knownNames = @('db.dump', 'data.zip', 'app.env', 'SHA256SUMS', 'referenced-files.txt')
    if ([int]$s.KEEP_DAYS -gt 0) {
        $limit = [DateTime]::UtcNow.AddDays(-[int]$s.KEEP_DAYS).ToString('yyyyMMddTHHmmssZ', [Globalization.CultureInfo]::InvariantCulture)
        foreach ($old in Get-ChildItem -LiteralPath $places -Directory) {
            if ($old.Name -cnotmatch '^\d{8}T\d{6}Z(\.partial)?$' -or [string]::CompareOrdinal($old.Name, $limit) -ge 0 -or
                ($old.Attributes -band [IO.FileAttributes]::ReparsePoint)) { continue }
            $hasMarker = (Test-Path -LiteralPath (Join-Path $old.FullName 'SHA256SUMS') -PathType Leaf) -or $old.Name.EndsWith('.partial')
            if (!$hasMarker) { Write-Step "Kept, missing ownership marker: $($old.FullName)"; continue }
            $entries = @(Get-ChildItem -LiteralPath $old.FullName -Force)
            $unexpected = $entries | Where-Object { $_.PSIsContainer -or ($knownNames -cnotcontains $_.Name) }
            if ($unexpected) { Write-Step "Kept untouched, contains extra files: $($old.FullName)"; continue }
            foreach ($name in $knownNames) {
                $target = Join-Path $old.FullName $name
                if (Test-Path -LiteralPath $target) { [IO.File]::Delete($target) }
            }
            [IO.Directory]::Delete($old.FullName)
            Write-Step "Deleted old backup: $($old.FullName)"
        }
    }
} catch {
    Write-Step "ERROR: $($_.Exception.Message)"
    exit 1
} finally {
    if ($lock) { $lock.Dispose() }
}
