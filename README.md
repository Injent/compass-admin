# compassadmin

This project was created using the [Ktor Project Generator](https://start.ktor.io).

## Building & Running

To build or run the project, use one of the following tasks:

| Task              | Description       |
|-------------------|-------------------|
| `./gradlew test`  | Run the tests     |
| `./gradlew build` | Build the project |
| `./gradlew run`   | Run the server    |
| `./gradlew buildImage` | Build a Docker image tarball with Jib |
| `./gradlew publishImageToLocalRegistry` | Build `compassadmin:1` into the local Docker daemon |

If the server starts successfully, you'll see the following output:

```text
Application started
Responding at http://0.0.0.0:9001
```

## Frontend

The admin interface is a Vue 3 application in `frontend/` and uses the M3E Web Components package. The production bundle is committed under `static/vue/` so the regular Gradle and Docker builds do not require Node.js.

After changing the frontend, rebuild it with:

```shell
cd frontend
pnpm install
pnpm build
```

## Schedule review

`POST /api/siteUpdates` accepts a JSON array of `{ "name": "...", "url": "https://bgitu.ru/files/schedule.xls" }` objects and requires the `X-Api-Key` header with the `compassapi.apikey` value from `application.yaml`. The app downloads XLS and XLSX files and saves them in the review queue. HTTPS links are accepted from `bgitu.ru` and `www.bgitu.ru` by default. Set `COMPASS_SCHEDULE_SOURCE_HOSTS` to a comma-separated list to use other trusted hosts.

The response contains the number of files added and any download errors in `{ "added": 0, "errors": [] }`. A response with download errors uses status 502 and includes the count of files that were saved successfully.

## Firebase Cloud Messaging

The Notifications tab requires the `SUPERUSER` role. The server initializes Firebase Admin SDK on the first send using the service account key at `google/firebase-secret.json`. The SDK takes the project ID from the key. Enable the Firebase Cloud Messaging API for that project and give the service account the `cloudmessaging.messages.create` permission, for example via the `roles/firebasecloudmessaging.admin` role.

Docker Compose mounts the key read-only at `/app/google/firebase-secret.json`. Mobile clients must subscribe to the topics `general`, `schedule` and `important` to receive the corresponding broadcasts. To receive messages through FCM on iOS, configure the app's APNs authentication key in Firebase Console.

Pushes carry `notificationType`, `title`, `body` and `postedAt` directly in FCM `data`. The app displays the notification. The `general`, `schedule` and `important` topics map to `BROADCAST`, `SCHEDULE_CHANGE` and `SEVERE` respectively. Sends to an FCM token use `BROADCAST`. The server sets `postedAt` as an ISO 8601 UTC string. The iOS app needs the Remote notifications background mode to handle data in the background.

## Schedule confirmation

Confirmation sends only new or changed schedule files. A blue dot at the end of the file-name area marks pending changes. The comparison includes cell values, formulas, merged cells, sheet names and the file name; validation notes and highlighting are ignored.

Successful confirmation saves the comparison fingerprints in SQLite (`schedule_file_approvals`). Failed submissions keep changes pending. The first confirmation after installing the tracker sends all active files. Subsequent confirmations send only changes, while removed groups are handled separately. Saving in the local editor runs the schedule validator.

## Local schedule files

The editor and validator work with Excel files stored on disk. Set `COMPASS_SCHEDULE_DIR` to choose the storage directory. The default is `schedules` next to the file configured by `COMPASS_DB_PATH`, or `data/schedules` when neither variable is set. Back up the schedule directory together with the SQLite database.

To import existing Excel files and keep their current IDs, place one workbook per folder in `data/schedules/import/<file ID>/<schedule name>.xlsx` before starting the server. Keeping the file ID associates the imported workbook with its existing group records. The same layout accepts `.xls` files. The server skips IDs already stored locally.

The authenticated `GET /api/schedule/editor/{fileId}` returns the workbook revision, first sheet layout, cell formatting, and validation messages. Send changes to `PUT /api/schedule/editor/{fileId}` as `{revision, changes, layoutChanges}`. The editor sends text changes when a cell loses focus or the user presses Enter, and sends layout changes after a resize or deletion. A stale revision yields HTTP 409 so the client can preserve unsaved edits.

## Docker

The Gradle Ktor plugin builds the image through Jib. Secret and mutable runtime files are not copied into the image:

- `application.yaml` is mounted as `/app/config/application.yaml`
- For push notifications, mount `google/firebase-secret.json` read-only as `/app/google/firebase-secret.json`
- SQLite and schedule files are mounted as `/app/data`

```shell
cp application.example.yaml application.yaml
mkdir -p data
# Replace placeholders in application.yaml.

./gradlew publishImageToLocalRegistry
docker run --rm -p 9001:9001 \
  -v "$PWD/application.yaml:/app/config/application.yaml:ro" \
  -v "$PWD/data:/app/data" \
  compassadmin:1
```

On Windows PowerShell:

```powershell
Copy-Item application.example.yaml application.yaml
New-Item -ItemType Directory -Force data
# Replace placeholders in application.yaml.

.\gradlew.bat publishImageToLocalRegistry
docker run --rm -p 9001:9001 `
  -v "${PWD}\application.yaml:/app/config/application.yaml:ro" `
  -v "${PWD}\data:/app/data" `
  compassadmin:1
```

`templates`, `static`, and `system_instructions.txt` are copied into the image. The container uses `/app/data/compassadmin.db` and `/app/data/schedules`.

If you already have `compassadmin.db` in the project root, move or copy it to `data/compassadmin.db` before running the container. If the file is absent, the application creates the SQLite schema on startup.

## GitHub image publishing

`.github/workflows/docker-image.yml` builds and publishes the image to GitHub Container Registry:

```text
ghcr.io/<owner>/<repository>:<commit-sha>
ghcr.io/<owner>/<repository>:latest
```

The workflow does not need application secrets because they are only used at runtime. On the server, copy `docker-compose.example.yml` to `docker-compose.yml`, replace `ghcr.io/OWNER/REPOSITORY:latest`, and keep these files next to it:

```text
application.yaml
google/firebase-secret.json
data/
```

Then run:

```shell
docker compose pull
docker compose up -d
```

## Guide

`/guide` opens from the schedule's Help button in a new tab. Each UTF-8 file in `static/guide` named `1. Question.md`, `2. Another question.md`, etc. becomes an accordion panel. Numeric prefixes determine sorting and are hidden in titles. Files without this naming format are ignored. The first panel starts open; multiple panels may remain open.

Markdown supports headings, emphasis, lists, links, tables, code and images (`![Description](https://example.com/image.png)`). Raw HTML is displayed as text. Edits appear after reloading the guide, without rebuilding or restarting the server. The guide files are part of the project and are packaged into the Docker image with the rest of `static`. To publish guide changes in Docker, rebuild and deploy the image; no separate data volume is required.
