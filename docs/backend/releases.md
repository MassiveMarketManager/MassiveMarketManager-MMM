# Releases

A release consists of two images: the application with the page, and the migrations of the database. Only CI builds and publishes them, from a tag. They are kept in a private registry (`ghcr.io`). Production starts exactly these images and builds nothing itself.

## Build a release

1. Cut the branch `release-<version>` from `dev`. A hotfix is made on its `hotfix-<version>` branch.
2. Set the version in `backend/pom.xml`, `frontend/package.json` and `frontend/package-lock.json`. CI compares these with the tag. Also set it in `OpenApiConfig.java`, which CI does not compare.
3. Put the tag on the commit. Only organization admins can create tags.

| Tag | For | Allowed on |
|---|---|---|
| `v1.2.3` | release | `release-*` |
| `v1.2.3-hotfix` (a second one: `v1.2.3-hotfix.2`) | hotfix | `hotfix-*` |
| `v1.2.3-rc.1` | rehearsal | `dev`, `release-*` |

The workflow `Release image` then checks the tag and the version, builds both images, checks their content, scans them and publishes them. The version is not compared for a rehearsal. A published version is never replaced: if something has to change, use a new version. If a run fails after it has sent an image, delete this version of both packages in the registry before the next run. Use the digests only from a green run.

The same build and scan run on pull requests, but publish nothing: on every one into `dev`, `release-*` and `hotfix-*`, and on those into `feature/backend` that change the image or the dependencies. The page then comes from `feature/frontend`.

## Start a release

The summary of the run shows two lines for `backend/.env`:

```
APP_IMAGE_DIGEST=sha256:...
MIGRATE_IMAGE_DIGEST=sha256:...
```

The registry is private: the host needs a login that can only read packages. Always replace both lines together, then run in `backend`, with the files of the same tag:

```bash
docker compose --profile prod pull
docker compose --profile prod up -d
```

Nothing in the images depends on the environment. So the same digests can first be tried in a test environment and then used in production.

The way back is the same with the two older lines. The database stays at its newer schema, because migrations are never undone: first check that the older version can work with it.

## Known vulnerabilities

Every build installs the security updates of the system packages in both images, and never takes this step from a build cache. No package is added.

The scan refuses an image with a critical vulnerability, and one with a high vulnerability that has a fix. All others are only listed in the report. For system packages the severity is the one the distribution gives, not the one of the general database (NVD). The newest release is scanned again every week, because new vulnerabilities become known later.

The scanner does not see the libraries inside the built JavaScript of the page. The dependency review and Dependabot check those in `package-lock.json`.

There are no exceptions for critical vulnerabilities. A high one that does not matter here, or cannot be fixed yet, can be accepted for at most 90 days in `backend/ops/scan/exceptions.json`:

```json
[
  {
    "id": "CVE-2026-1",
    "package": "name of the package in the report",
    "reason": "why it does not matter here",
    "expires": "2027-01-31"
  }
]
```

After this day the scan refuses the image again.
