# Restores one backup into a NEW database and a NEW folder. It never changes the current ones, so it is also
# the way to test a backup. README.md explains how to switch the application to the restored data.
# Usage: powershell -ExecutionPolicy Bypass -File restore.ps1 <backup folder> <new database name> <new data folder> [settings file]
param(
    [Parameter(Mandatory)][string]$BackupFolder,
    [Parameter(Mandatory)][string]$NewDatabase,
    [Parameter(Mandatory)][string]$NewDataFolder,
    [string]$SettingsFile = (Join-Path $PSScriptRoot 'backup.env')
)
. (Join-Path $PSScriptRoot 'common.ps1')

try {
    $s = Read-Settings $SettingsFile
    if (!(Test-Path -LiteralPath (Join-Path $BackupFolder 'SHA256SUMS') -PathType Leaf)) { throw "Not a complete backup: $BackupFolder" }
    if ($NewDatabase -cnotmatch '^[a-z][a-z0-9_]{0,62}$') { throw 'Use lowercase letters, digits and _ for the database name' }
    if (Test-Path -LiteralPath $NewDataFolder) { throw "The folder already exists: $NewDataFolder" }
    if (!(Test-Path -LiteralPath (Join-Path $BackupFolder 'data.zip') -PathType Leaf)) { throw 'This backup was made on Linux. Restore it there with restore.sh.' }
    # .NET and PowerShell can have different current folders, so full paths are used from here on.
    $set = (Get-Item -LiteralPath $BackupFolder).FullName

    Write-Output 'Checking the backup ...'
    Test-Checksums $set

    # createdb fails when the database exists, so existing data is never overwritten.
    Write-Output "Restoring the database into $NewDatabase ..."
    $null = Invoke-Pg $s 'createdb' "-T template0 $NewDatabase" '' ''
    $null = Invoke-Pg $s 'pg_restore' "--exit-on-error --no-owner -d $NewDatabase" "$set\db.dump" ''

    Write-Output "Restoring the files into $NewDataFolder ..."
    $target = (New-Item -ItemType Directory -Path $NewDataFolder).FullName
    [IO.Compression.ZipFile]::ExtractToDirectory("$set\data.zip", $target)

    Write-Output 'Restored. Users, conversations and documents:'
    foreach ($table in 'users', 'chat_sessions', 'knowledge_documents') {
        Write-Output ("  {0}: {1}" -f $table, (Invoke-Pg $s 'psql' "-X -At -d $NewDatabase -c `"SELECT count(*) FROM $table`"" '' ''))
    }
} catch {
    Write-Output "ERROR: $($_.Exception.Message)"
    exit 1
}
