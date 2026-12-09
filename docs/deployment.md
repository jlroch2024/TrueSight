# The Live Site

> **Retired on 10 December 2026.** The live site was shut down after the course, and the Deploy workflow that updated
> it was removed. Its database was exported first and lives on as a local copy. This page is kept as the record of how
> it ran, and as the steps to rebuild it.

TrueSight runs on Google Cloud, in Singapore (`asia-southeast1`), in the project `truesight-509715`. This page says
what runs where, how a merge reaches the live site, and every step used to set it up, so anyone can rebuild it.

## What Runs Where

| Piece | Google Cloud name | What it does |
|---|---|---|
| The app | Cloud Run service `truesight` | Runs the one Docker image (`Dockerfile`): the backend, which also serves the website |
| The database | Cloud SQL instance `truesight-db`, database `truesight`, user `truesight` | PostgreSQL 16. The app reaches it through Cloud Run's Cloud SQL connection, never over the open internet |
| Secrets | Secret Manager: `DATABASE_PASSWORD`, `JWT_SECRET`, `GEMINI_API_KEY` | Handed to the app as environment variables when it starts. They never appear in this repository |
| The app's identity | Service account `truesight-app` | Allowed only to connect to the database and read the secrets |
| The deployer's identity | Service account `github-deployer` | Used by GitHub Actions to deploy. Its key is in GitHub's encrypted secrets as `GCP_SA_KEY` |
| Spending alert | Billing, Budgets & alerts: `TrueSight` | Emails at 50%, 90% and 100% of the monthly budget |

Everything else the app needs is a plain environment variable on the Cloud Run service, not a secret:
`SPRING_PROFILES_ACTIVE=prod`, `DATABASE_URL`, `DATABASE_USERNAME`, `GEMINI_MODEL`, `SEC_USER_AGENT`,
`LOGO_DEV_TOKEN`, `ANALYST_EMAILS` and, optionally, `AI_DAILY_REPORT_LIMIT`. `LOGO_DEV_TOKEN` is Logo.dev's publishable key: it is made to be seen in the
browser, which is where the graph's logos are loaded, so it is not a secret. Without it, the graph shows letters
instead of logos. `ANALYST_EMAILS` is the comma-separated emails that are Analysts (empty means nobody is). It is read
when the app starts, so change it on the service and let it restart.

## How a Merge Reaches the Live Site

1. A pull request is merged into `main`.
2. The **CI** workflow runs every test, exactly as on the pull request.
3. Only if CI passes, the **Deploy** workflow (`.github/workflows/deploy.yml`) starts. It uploads the code to Google
   Cloud, which builds the image from the `Dockerfile` and starts it.
4. The old version keeps answering until the new one is ready, so the site never goes down. The whole trip usually
   takes about 10 minutes.

If CI fails, nothing is deployed, and the live site keeps the last working version. Every deploy keeps the settings
and secrets already on the service, so the workflow never needs to know them.

## Everyday Tasks

The commands below are for PowerShell, where a backtick (`` ` ``) at the end of a line continues the command on the
next line. They need the Google Cloud CLI, logged in with `gcloud auth login`.

| Task | How |
|---|---|
| See what went wrong on the live site | Cloud Run, `truesight`, **Logs**. Or `gcloud run services logs read truesight --region asia-southeast1` |
| Watch a deploy | GitHub, **Actions**, **Deploy** |
| Go back to the previous version | Cloud Run, `truesight`, **Revisions**, pick the last working one, **Manage traffic**, send it 100% |
| Pause the database to save money (the site stops working) | `gcloud sql instances patch truesight-db --activation-policy=NEVER` |
| Start it again | `gcloud sql instances patch truesight-db --activation-policy=ALWAYS` |
| Change a secret, e.g. a new Gemini key | Secret Manager, the secret, **New version**. Then redeploy (merge anything, or re-run the last Deploy) so the app reads it |
| Change how many reports Gemini may read in a day | `gcloud run services update truesight --region asia-southeast1 --update-env-vars="AI_DAILY_REPORT_LIMIT=50"`. The default is 100, counted across the whole app from midnight UTC; it is a brake on cost, not an invoice (two jobs at once may pass it by a few reports). Past it, a holding that needs a report read says Failed, and Analyse tries it again the next day. A report already read never counts. Gemini's prices double on 1 January 2027, so lower it then. A portfolio is also held to 100 holdings. Name searches have their own limit, `AI_DAILY_NAME_SEARCH_LIMIT` (default 500) |
| Set or change the Logo.dev token, for the graph's logos | `gcloud run services update truesight --region asia-southeast1 --update-env-vars="LOGO_DEV_TOKEN=pk_..."`. This starts a new revision with it, keeping every other setting |
| Add Logo.dev's secret key, for the logos of companies without a ticker (optional) | It is a real secret, so it goes in Secret Manager: `gcloud secrets create LOGO_DEV_SECRET_KEY --data-file=<file holding sk_...>`, then `gcloud secrets add-iam-policy-binding LOGO_DEV_SECRET_KEY --member="serviceAccount:truesight-app@truesight-509715.iam.gserviceaccount.com" --role="roles/secretmanager.secretAccessor"`, then `gcloud run services update truesight --region asia-southeast1 --update-secrets="LOGO_DEV_SECRET_KEY=LOGO_DEV_SECRET_KEY:latest"`. Without it, those companies show their first letter |

## The Daily News Check

Every day at 7:00 Singapore time, Google Cloud Scheduler calls `POST /api/news-checks/daily`, which checks the news for
every portfolio with an analysed holding. The address takes no login: it needs the secret `NEWS_SCHEDULER_TOKEN` in the
`X-Scheduler-Token` header, and a wrong or missing one is refused with 401. A Cloud Run service sleeps between
requests, so a timer inside the app would not fire reliably. Set `NEWS_DAILY_ENABLED=false` on the service to turn it
off (the address then answers 202 and checks nothing).

Run this once, in PowerShell, as the product owner:

```powershell
gcloud services enable cloudscheduler.googleapis.com

# 1. The secret
$schedulerToken = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
$f = New-TemporaryFile
[IO.File]::WriteAllText($f, $schedulerToken)
gcloud secrets create NEWS_SCHEDULER_TOKEN --data-file=$f; Remove-Item $f

# 2. Let the app read it
gcloud secrets add-iam-policy-binding NEWS_SCHEDULER_TOKEN `
  --member="serviceAccount:truesight-app@truesight-509715.iam.gserviceaccount.com" `
  --role="roles/secretmanager.secretAccessor"

# 3. Hand it to the service (this starts a new revision and keeps every other setting)
gcloud run services update truesight --region asia-southeast1 `
  --update-secrets="NEWS_SCHEDULER_TOKEN=NEWS_SCHEDULER_TOKEN:latest"

# 4. The daily job: 7:00 every day, Singapore time
$url = gcloud run services describe truesight --region asia-southeast1 --format="value(status.url)"
gcloud scheduler jobs create http truesight-daily-news --location asia-southeast1 `
  --schedule "0 7 * * *" --time-zone "Asia/Singapore" `
  --uri "$url/api/news-checks/daily" --http-method POST `
  --headers "X-Scheduler-Token=$schedulerToken"
```

To try it now: `gcloud scheduler jobs run truesight-daily-news --location asia-southeast1`. To change the secret, add a
new version in Secret Manager, redeploy, and run `gcloud scheduler jobs update http truesight-daily-news --location
asia-southeast1 --update-headers "X-Scheduler-Token=<new value>"`.

## Setting It Up From Nothing

This was done once, by hand. It never needs doing again unless the project is rebuilt.

### 1. Project, Billing and Spending Alert

1. In the Google Cloud website, create a project and link it to the billing account that holds the credits.
2. **Before anything costs money:** Billing, **Budgets & alerts**, **Create budget**. Name `TrueSight`, only this
   project, a monthly amount, alerts at 50%, 90% and 100%, emailed to billing admins. A budget **warns**; it does not
   stop spending.
3. Install the Google Cloud CLI, then:

   ```powershell
   gcloud auth login
   gcloud config set project truesight-509715
   gcloud config set run/region asia-southeast1
   ```

### 2. Services and Database

```powershell
gcloud services enable run.googleapis.com sqladmin.googleapis.com secretmanager.googleapis.com `
  artifactregistry.googleapis.com cloudbuild.googleapis.com

gcloud sql instances create truesight-db --database-version=POSTGRES_16 --edition=ENTERPRISE `
  --tier=db-f1-micro --region=asia-southeast1 --storage-size=10GB --availability-type=zonal
gcloud sql databases create truesight --instance=truesight-db
```

Then make a long random password, create the database user with it, and save it as a secret, without it ever
appearing on screen or in a file that stays behind:

```powershell
$dbPassword = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
gcloud sql users create truesight --instance=truesight-db --password=$dbPassword
```

### 3. Secrets

Run this in the same PowerShell window as step 2, which still holds `$dbPassword`. Each secret is written to a
temporary file, stored, and the file deleted. `DATABASE_PASSWORD` is the password from step 2, `JWT_SECRET` a new long random value, and `GEMINI_API_KEY` the team's Gemini key.

```powershell
$jwtSecret = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
$geminiKey = Read-Host "Gemini API key"
foreach ($pair in @(@("DATABASE_PASSWORD", $dbPassword), @("JWT_SECRET", $jwtSecret), @("GEMINI_API_KEY", $geminiKey))) {
  $name = $pair[0]; $f = New-TemporaryFile
  [IO.File]::WriteAllText($f, $pair[1])
  gcloud secrets create $name --data-file=$f; Remove-Item $f
}
gcloud secrets list
```

### 4. The App's Identity

The app runs as its own service account, allowed only what it needs: connect to the database and read the secrets.

```powershell
gcloud iam service-accounts create truesight-app --display-name="TrueSight app"
$app = "serviceAccount:truesight-app@truesight-509715.iam.gserviceaccount.com"
gcloud projects add-iam-policy-binding truesight-509715 --member=$app --role=roles/cloudsql.client
gcloud projects add-iam-policy-binding truesight-509715 --member=$app --role=roles/secretmanager.secretAccessor
```

Google Cloud builds the image using the project's default compute service account, which needs permission to build
for Cloud Run:

```powershell
$number = gcloud projects describe truesight-509715 --format="value(projectNumber)"
gcloud projects add-iam-policy-binding truesight-509715 `
  --member="serviceAccount:$number-compute@developer.gserviceaccount.com" --role=roles/run.builder
```

### 5. The First Deploy

Run this in the repository root. It uploads the code (never `.env`: see `.gcloudignore`), builds the image, and
starts the service with its settings and secrets. Every later deploy keeps them.

```powershell
gcloud run deploy truesight --source . --region asia-southeast1 --allow-unauthenticated `
  --service-account=truesight-app@truesight-509715.iam.gserviceaccount.com `
  --add-cloudsql-instances=truesight-509715:asia-southeast1:truesight-db `
  --set-env-vars="SPRING_PROFILES_ACTIVE=prod,DATABASE_URL=jdbc:postgresql:///truesight?cloudSqlInstance=truesight-509715:asia-southeast1:truesight-db&socketFactory=com.google.cloud.sql.postgres.SocketFactory,DATABASE_USERNAME=truesight,GEMINI_MODEL=gemini-3.8-flash,SEC_USER_AGENT=TrueSight contact@truesight.com" `
  --set-secrets="DATABASE_PASSWORD=DATABASE_PASSWORD:latest,JWT_SECRET=JWT_SECRET:latest,GEMINI_API_KEY=GEMINI_API_KEY:latest" `
  --memory=1Gi --max-instances=1 --no-cpu-throttling --min-instances=1
```

- `--allow-unauthenticated` lets anyone open the site. TrueSight's own log-in protects the data.
- `DATABASE_URL` names Google's Cloud SQL connector (in `pom.xml`), which reaches the database through Cloud Run's
  Cloud SQL connection using the app's identity. It holds no password.
- `--max-instances=1` makes the SEC's 10 requests a second and Google News's one true with no shared pacing: both are
  paced in one server's memory. One server handles a course demo's traffic, and it keeps the small database from running
  out of connections. Two servers still overlap for a moment during a deploy, so work that must not be done twice is
  guarded by database locks (`DatabaseLock`).
- `--no-cpu-throttling` keeps the CPU between requests. Cloud Run's default stops it when no request is running, which
  would stall background analysis and news checks and stop the server's 30-second renewal in the `workers` table, so
  its running work would be taken for interrupted.
- `--min-instances=1` keeps one server always running, so that renewal and the every-minute look for interrupted work
  never stop. It costs more, because that server is billed all the time.

A service that is already running does not need the first deploy again. Change it once with:

```powershell
gcloud run services update truesight --region asia-southeast1 --max-instances=1 --no-cpu-throttling --min-instances=1
```

It prints the live link when it finishes. Open it, sign up and log in, and check `/swagger-ui.html`.

### 6. Automatic Deploys From GitHub

GitHub Actions deploys as its own service account, allowed only to deploy:

```powershell
gcloud iam service-accounts create github-deployer --display-name="GitHub Actions deployer"
$deployer = "serviceAccount:github-deployer@truesight-509715.iam.gserviceaccount.com"
foreach ($role in @("roles/run.sourceDeveloper", "roles/iam.serviceAccountUser",
                    "roles/serviceusage.serviceUsageConsumer", "roles/logging.viewer")) {
  gcloud projects add-iam-policy-binding truesight-509715 --member=$deployer --role=$role
}
```

Then give GitHub its key, and delete the file straight away:

```powershell
gcloud iam service-accounts keys create key.json `
  --iam-account=github-deployer@truesight-509715.iam.gserviceaccount.com
```

1. On GitHub: the repository, **Settings**, **Secrets and variables**, **Actions**, **New repository secret**.
2. Name `GCP_SA_KEY`. Paste the whole of `key.json` as the value. **Add secret**.
3. Delete `key.json`: `Remove-Item key.json`. Never commit it. Anyone holding it can deploy.

From then on, every merge into `main` that passes CI updates the live site.
