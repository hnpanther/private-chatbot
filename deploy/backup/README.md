# Backup and restore

One backup is one folder. It holds the database and the files from the same run, because neither is complete without the other. The application keeps running during a backup.

```text
20260405T213000Z/        date and time in UTC
  db.dump                database: users, conversations, documents, embeddings, settings
  data.tar or data.zip   the "data" folder: documents, chat files, logo (tar on Linux, zip on Windows)
  app.env                settings of the application, only when CONFIG_FILE is set
  SHA256SUMS             checksums of the files above
```

A folder that ends in `.partial` belongs to a run that failed or is still active. Never restore from it.

| File | Purpose |
|---|---|
| `backup.env.example` | Settings. Copy it to `backup.env` |
| `backup.sh`, `backup.ps1` | Make a backup on Linux or Windows |
| `restore.sh`, `restore.ps1` | Restore a backup into a new database and a new folder |
| `common.sh`, `common.ps1` | Used by the scripts above |
| `private-chatbot-backup.service`, `.timer` | Nightly run on Linux |

The scripts need no internet access. They use the PostgreSQL tools inside the database container. Restoring a Windows backup on Linux also needs `python3`. A Linux backup cannot be restored with `restore.ps1`.

## 1. Settings

Copy `backup.env.example` to `backup.env` and set at least `DATA_DIR` and `BACKUP_DIR`. `DATA_DIR` must be the folder that the application really uses. With the Compose file of this project it is `data` in the project root.

Set `COPY_TO` to a folder on another machine, such as a mounted network share. A backup that stays on the same server is lost together with it.

**PostgreSQL without Docker:** leave `DB_CONTAINER` empty and set `DB_HOST`, `DB_PORT` and `PG_BIN`. `pg_dump` must not be older than the server. Put the password in the password file of the account that runs the backup, in the form `127.0.0.1:5432:*:postgres:PASSWORD`. The file is `~/.pgpass` with mode `600` on Linux and `%APPDATA%\postgresql\pgpass.conf` on Windows.

## 2. Linux

Run it once by hand:

```bash
cd /opt/private-chatbot/deploy/backup
sudo bash backup.sh
```

Then run it every night at 01:00. Change the path in the `.service` file first when the project is in another folder.

```bash
sudo cp private-chatbot-backup.service private-chatbot-backup.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now private-chatbot-backup.timer
```

Check the result with `systemctl status private-chatbot-backup.service` or `journalctl -u private-chatbot-backup.service`.

## 3. Windows

Run it once by hand:

```powershell
powershell -ExecutionPolicy Bypass -File D:\private-chatbot\deploy\backup\backup.ps1
```

Then run it every night at 01:00. Use an administrator PowerShell. The task uses your account and runs only while you are signed in, because Docker Desktop also needs a signed-in user.

```powershell
schtasks /Create /TN "PrivateChatbotBackup" /SC DAILY /ST 01:00 /TR "powershell -NoProfile -ExecutionPolicy Bypass -File D:\private-chatbot\deploy\backup\backup.ps1"
```

Each run is written to `backup.log` in `BACKUP_DIR`. A failed run also gives the task the result `1`.

## 4. Test a backup

Do this after the first backup and then every few months. The restore scripts create a new database and a new folder, and stop when one of them exists. The running application is not touched.

```bash
sudo bash restore.sh /backup/private-chatbot/20260405T213000Z chatbot_test /tmp/chatbot-test
```

```powershell
powershell -ExecutionPolicy Bypass -File restore.ps1 E:\chatbot-backup\20260405T213000Z chatbot_test D:\chatbot-test
```

The script checks the checksums and prints the number of users, conversations and documents. Compare them with the dashboard. Then delete the test folder and the test database:

```bash
docker exec private-chatbot-db dropdb -U postgres chatbot_test
```

## 5. Restore after a failure

1. On a new server, start the database container first and create `backup.env`. If `CONFIG_FILE` was set, `app.env` in the backup holds the old application settings. The embedding model and `PGVECTOR_DIMENSIONS` must stay the same.
2. Stop the application: `docker stop private-chatbot-app`.
3. Restore into new names, for example database `chatbot_restored` and folder `/opt/private-chatbot/data-restored`.
4. Rename the current `data` folder to `data-old`, and `data-restored` to `data`.
5. Change the database name at the end of `DB_URL` in the `.env` file of the application to `chatbot_restored`. Change `DB_NAME` in `backup.env` as well, otherwise later backups save the old database.
6. Start the application with the Compose command and sign in. Open one document and one old conversation.
7. Keep the old database and `data-old` until everything was checked.

Use the application version of the backup or a newer one. A newer version upgrades the database when it starts.

## Notes

- **Keep `APP_MODEL_KEY_ENCRYPTION_KEY` in a second place.** Without it, the model keys in a restored database cannot be read. When `CONFIG_FILE` is set, the backup contains this key together with the encrypted values, so store such a backup as carefully as the keys themselves.
- **Protect the backups.** They contain all conversations and documents, and `app.env` contains passwords. The Linux scripts make them readable for their owner only. On Windows, limit access to the folder yourself. The backups are not encrypted.
- **S3 storage:** with `APP_STORAGE_TYPE=s3` the documents are in the bucket and not in `DATA_DIR`. These scripts do not save them, so back up the bucket with the tools of the S3 server.
- **Not included:** the logs, the model servers, the Docker images and the external report database.
- **Old backups** are deleted after `KEEP_DAYS`, only after a successful run, and only when a folder holds nothing but the files above.
