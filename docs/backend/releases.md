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

The workflow `Release image` then checks the tag and the version, builds both images, checks their content, scans them and publishes them. The version is not compared for a rehearsal. A published version is never replaced: if something has to change, use a new version. If a run fails after it has sent an image, delete this version of both packages in the registry before the next run (GitHub deletes the only version of a package just together with the package). Never delete the version of a green run: production may be using it. Use the digests only from a green run.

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

The scan refuses an image with a critical vulnerability, and one with a high vulnerability that has a fix. All others are only listed in the report. For the packages of Ubuntu the severity is the one Ubuntu gives; Alpine gives none, there it comes from the general database (NVD). If NVD says critical and the scanner something lower, for a package of Ubuntu or a library, the scan refuses the image as soon as there is a fix, and marks the vulnerability in the report until then. The scan also fails if its database does not know the version of the system in the image, or has no severities of NVD.

The newest release is scanned again every week, because new vulnerabilities become known later.

The scanner does not see the libraries inside the built JavaScript of the page. The dependency review and Dependabot check those in `package-lock.json`.

A vulnerability that does not matter here, or cannot be fixed yet, can be accepted for a limited time in `backend/ops/scan/exceptions.json`:

```json
[
  {
    "id": "CVE-2026-1",
    "package": "name of the package in the report",
    "reason": "why it is accepted",
    "accepted": "2027-01-20",
    "expires": "2027-01-31"
  }
]
```

From `accepted` to `expires` it may be at most 14 days for a critical vulnerability (also if only NVD calls it critical) and 90 days for a high one. After the last day the scan refuses the image again. An exception counts for both images, so the reason must be true for both. If there is already a fix, the reason must say why it cannot be taken at once. The weekly scan reads the file on `dev`: an exception made on a `hotfix-*` or `release-*` branch must get there too.
