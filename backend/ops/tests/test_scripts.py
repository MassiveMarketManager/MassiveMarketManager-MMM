"""The scripts of the release and the scan, with docker, curl and sleep replaced: nothing is built, sent or downloaded."""
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest
import zipfile

OPS = pathlib.Path(__file__).resolve().parents[1]
BASH = shutil.which("bash")
IMAGES = ["ghcr.io/massivemarketmanager/massivemarketmanager-" + name for name in ("backend", "migrate")]
DIGESTS = ["sha256:" + letter * 64 for letter in "ab"]

CURL = r"""#!/usr/bin/env bash
input=""; for a in "$@"; do [ "$a" = "-" ] && input="$(cat)"; done
echo "curl $*" >> "$LOG"
url="${*: -1}"
pushes="$(grep -c '^docker push' "$LOG")"
case "$url" in
  */token*)
    if [ -n "$input" ]; then
      [ "$input" = 'user = "u:s3cret"' ] || exit 22
      echo '{"token":"tok"}'
    elif [ "$pushes" -ge 2 ]; then printf '%s' "${ANONYMOUS_AFTER:-401}"
    else printf '%s' "${ANONYMOUS:-401}"; fi ;;
  *)
    [ "$input" = 'header = "Authorization: Bearer tok"' ] || { printf 401; exit; }
    if [[ "$url" == */sha256:* ]]; then
      echo x >> "$LOG.digest"
      if [ "$(wc -l < "$LOG.digest")" -le "${DIGEST_FAILS:-0}" ]; then printf 503; else printf 200; fi
    elif [[ "$url" == *-migrate/* ]]; then printf '%s' "${MIGRATE:-404}"
    else printf '%s' "${APP:-404}"; fi ;;
esac
"""

DOCKER = r"""#!/usr/bin/env bash
echo "docker $*" >> "$LOG"
last="${*: -1}"
case "$1" in
  login) [ "$(cat)" = s3cret ] ;;
  push) [[ "$last" != *"${PUSH_FAILS:-none}"* ]] || [ "$(grep -c "^docker push.*$last" "$LOG")" -gt "${TIMES:-9}" ] ;;
  build) [ -z "${BUILD_FAILS:-}" ] ;;
  create) last="${last##*/mmm-}"; echo "${last%:*}" ;;
  cp) cp -r "$RESULTS/${3/:/}" "$4" ;;
  image)
    case "$*" in
      *Config.User*mmm-app:*) echo "${APP_USER:-app}" ;;
      *Config.User*) echo "${MIGRATE_USER:-65534:65534}" ;;
      *) letter=a; [[ "$last" != *-migrate:* ]] || letter=b
         [ -n "${NO_DIGEST:-}" ] || echo "${last%:*}@sha256:$(printf "$letter%.0s" {1..64})" ;;
    esac ;;
  buildx)
    for m in ${MISSING:-}; do [[ "$last" != *"$m" ]] || { echo "ERROR: $last: not found"; exit 1; }; done
    [ -z "${OFFLINE:-}" ] || { echo "ERROR: dial tcp: timeout"; exit 1; } ;;
  run)
    [[ "$*" != *"${RUN_FAILS:-no such text}"* ]] || exit 1
    for a in "$@"; do [[ "$a" != *:/out ]] || out="${a%:/out}"; done
    case "$*" in
      *docker-archive:*)
        cp "$RESULTS/packages.json" "$out/"
        cp "$RESULTS/found-$(basename "$(dirname "$out")").json" "$out/found.json" ;;
      *pkg:*) cp "$RESULTS/control.json" "$out/" ;;
      *"mmm-app:ci -c find /opt/app -writable") printf '%s' "${WRITABLE:-}" ;;
      *"--user 0"*mmm-app:ci*/var/lib/apt*) printf '%s' "${APT_LEFT:-}" ;;
      *"--user 0"*mmm-migrate:ci*/var/cache/apk*) printf '%s' "${APK_LEFT:-}" ;;
    esac ;;
esac
"""


class ScriptTest(unittest.TestCase):

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.folder = pathlib.Path(temporary.name)
        programs = self.folder / "programs"
        programs.mkdir()
        for name, text in (("curl", CURL), ("docker", DOCKER), ("sleep", "#!/usr/bin/env bash\n")):
            (programs / name).write_text(text, encoding="utf-8", newline="\n")
            (programs / name).chmod(0o755)
        self.log = self.folder / "log"
        self.working_directory = self.folder
        self.environment = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")} | {
            "PATH": f"{programs}{os.pathsep}{os.environ['PATH']}", "LOG": self.log.as_posix(),
            "REGISTRY_USER": "u", "REGISTRY_TOKEN": "s3cret", "RESULTS": self.folder.as_posix()}

    def run_script(self, script, *args, **environment):
        self.log.write_text("", encoding="utf-8")
        self.log.with_name("log.digest").unlink(missing_ok=True)
        result = subprocess.run([BASH, str(script), *args], env=self.environment | environment, capture_output=True,
                                encoding="utf-8", timeout=60, cwd=self.working_directory)
        self.assertNotIn("s3cret", self.log.read_text(encoding="utf-8") + result.stdout + result.stderr)
        return result

    def calls(self, start):
        return [line for line in self.log.read_text(encoding="utf-8").splitlines() if line.startswith(start)]


class BuildTest(ScriptTest):
    """The checks of the finished images."""

    def setUp(self):
        super().setUp()
        self.frontend = self.folder / "frontend"
        self.frontend.mkdir()
        (self.frontend / "package-lock.json").write_text("{}", encoding="utf-8")
        self.migrations = self.folder / "migrate/flyway/sql"
        shutil.copytree(OPS.parent / "src/main/resources/db/migration", self.migrations)
        self.app = self.folder / "app/opt/app"
        (self.app / "lib").mkdir(parents=True)
        self.page = {"index.html": "<html>", "assets/index.js": "x"}
        self.write()

    def write(self, page=None, jar=None):
        """What the page stage built, and what is in the jar of the application."""
        folder = self.folder / "page/page/dist"
        shutil.rmtree(folder, ignore_errors=True)
        for name, text in (self.page if page is None else page).items():
            (folder / name).parent.mkdir(parents=True, exist_ok=True)
            (folder / name).write_text(text, encoding="utf-8", newline="\n")
        with zipfile.ZipFile(self.app / "app.jar", "w") as file:
            for name, text in (page or self.page if jar is None else jar).items():
                file.writestr(f"static/{name}", text)

    def build(self, **environment):
        return self.run_script(OPS / "release/build-images.sh", str(self.frontend), "ci", **environment)

    def refused(self, message, **environment):
        result = self.build(**environment)
        self.assertEqual(result.returncode, 1, message)
        self.assertIn(message, result.stderr)

    def test_builds_all_images_and_accepts_good_ones(self):
        result = self.build()
        self.assertEqual(result.returncode, 0, result.stderr)
        builds = self.calls("docker build")
        self.assertEqual([b.split("--target ")[1] for b in builds],
                         [f"{stage} --tag localhost/mmm-{name}:ci ." for stage, name in
                          (("page", "page"), ("release", "app"), ("migrate", "migrate"))])
        self.assertTrue(all("--no-cache-filter migrate,runtime " in b for b in builds))

    def test_nothing_is_accepted_when_a_build_fails_or_the_frontend_is_missing(self):
        self.assertNotEqual(self.build(BUILD_FAILS="1").returncode, 0)
        (self.frontend / "package-lock.json").unlink()
        self.refused("No frontend")

    def test_the_migrations_are_those_of_the_repository(self):
        first = sorted(self.migrations.iterdir())[0]
        text = first.read_bytes()
        first.write_bytes(text + b"-- changed")
        self.refused("The migrations in the image")
        first.unlink()
        self.refused("The migrations in the image")
        first.write_bytes(text)
        (self.migrations / "V999__more.sql").touch()
        self.refused("The migrations in the image")

    def test_the_page_is_the_one_just_built(self):
        self.write(jar=self.page | {"index.html": "older"})
        self.refused("not the one that was just built")
        self.write(jar={"other.txt": "x"})
        self.refused("not the one that was just built")
        for page in ({"index.html": "", "assets/index.js": "x"}, {"index.html": "<html>"}):
            self.write(page)
            self.assertNotEqual(self.build().returncode, 0)

    def test_what_must_not_be_in_the_page(self):
        self.write(self.page | {"assets/icons.js": "fetch('https://api.iconify.design/x')"})
        self.refused("api.iconify.design")
        self.write(self.page | {".env.local": "x"})
        self.refused(".env file")

    def test_what_must_not_be_next_to_the_application(self):
        (self.app / "lib/.env").touch()
        self.refused(".env file")
        (self.app / "lib/.env").unlink()
        (self.app / "application.properties").touch()
        self.refused("more or less than app.jar and lib")

    def test_the_rights_and_leftovers_in_the_images(self):
        for message, environment in [("does not run as app", {"APP_USER": "root"}),
                                     ("do not run as 65534", {"MIGRATE_USER": "0:0"}),
                                     ("can write to /opt/app", {"WRITABLE": "/opt/app"}),
                                     ("package manager", {"APT_LEFT": "/x"}), ("package manager", {"APK_LEFT": "/x"}),
                                     ("Flyway does not start", {"RUN_FAILS": "--version"})]:
            with self.subTest(environment):
                self.refused(message, **environment)

    def test_a_check_that_cannot_run_is_red(self):
        for what in ("-writable", "/var/lib/apt", "/var/cache/apk"):
            with self.subTest(what):
                self.assertNotEqual(self.build(RUN_FAILS=what).returncode, 0)


class PublishTest(ScriptTest):

    def publish(self, **environment):
        return self.run_script(OPS / "release/publish-images.sh", "ci", "v0.2.0", **environment)

    def test_publishes_both_images_and_prints_the_digests(self):
        result = self.publish()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.calls("docker push"), [f"docker push --quiet {image}:v0.2.0" for image in IMAGES])
        self.assertIn("APP_IMAGE_DIGEST={}\nMIGRATE_IMAGE_DIGEST={}\n".format(*DIGESTS), result.stdout)

    def test_sends_nothing_when_something_is_wrong_before(self):
        for message, environment in [("is public", {"ANONYMOUS": "200"}), ("answered 500", {"ANONYMOUS": "500"}),
                                     ("already published", {"APP": "200"}), ("already published", {"MIGRATE": "200"}),
                                     ("answered 500", {"MIGRATE": "500"}), ("answered 401", {"APP": "401"})]:
            with self.subTest(environment):
                result = self.publish(**environment)
                self.assertEqual(result.returncode, 1)
                self.assertIn(message, result.stderr)
                self.assertEqual(self.calls("docker push"), [])

    def test_a_short_failure_is_tried_again(self):
        self.assertEqual(self.publish(PUSH_FAILS="migrate", TIMES="2").returncode, 0)
        self.assertEqual(self.publish(DIGEST_FAILS="2").returncode, 0)

    def test_a_lasting_failure_turns_the_run_red(self):
        result = self.publish(PUSH_FAILS="migrate")
        self.assertEqual(result.returncode, 1)
        self.assertNotIn("DIGEST=", result.stdout)
        self.assertEqual(self.publish(NO_DIGEST="1").returncode, 1)
        for environment in ({"DIGEST_FAILS": "9"}, {"ANONYMOUS_AFTER": "200"}):
            with self.subTest(environment):
                result = self.publish(**environment)
                self.assertEqual(result.returncode, 1)
                self.assertIn("do not use them", result.stderr)


class RepositoryTest(ScriptTest):
    """With a small repository of its own."""

    def setUp(self):
        super().setUp()
        self.repository = self.working_directory = self.folder / "repository"
        for script in ("release/check-tag.sh", "scan/download-released.sh"):
            target = self.repository / "backend/ops" / script
            target.parent.mkdir(parents=True)
            shutil.copy(OPS / script, target)
        (self.repository / "frontend").mkdir()
        self.commits = 0
        self.git("init", "--quiet")
        self.version("0.1.1")
        self.old = self.commit()
        workflow = self.repository / ".github/workflows/release-image.yml"
        workflow.parent.mkdir(parents=True)
        workflow.write_text("x", encoding="utf-8")
        self.version("0.2.0")
        self.start = self.commit()

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.repository), "-c", "user.name=t", "-c", "user.email=t@localhost",
                               "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false", *args], check=True,
                              env=self.environment, capture_output=True, encoding="utf-8").stdout.strip()

    def commit(self):
        # A number: two equal commits in the same second would be one and the same.
        self.commits += 1
        self.git("add", ".")
        self.git("commit", "--quiet", "--allow-empty", "--message", str(self.commits))
        return self.git("rev-parse", "HEAD")

    def version(self, version, **other):
        files = {"pom": version, "package": version, "lock": version, "lock_packages": version} | other
        (self.repository / "backend/pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><parent><version>9</version></parent>'
            f'<version>{files["pom"]}</version></project>', encoding="utf-8")
        (self.repository / "frontend/package.json").write_text(json.dumps({"version": files["package"]}))
        (self.repository / "frontend/package-lock.json").write_text(
            json.dumps({"version": files["lock"], "packages": {"": {"version": files["lock_packages"]}}}))

    def branch(self, name, commit="HEAD"):
        self.git("update-ref", f"refs/remotes/origin/{name}", commit)

    def check_tag(self, tag, create=True):
        if create:
            self.git("tag", "--force", tag)
        return self.run_script(self.repository / "backend/ops/release/check-tag.sh", tag).returncode == 0


class CheckTagTest(RepositoryTest):

    def test_every_kind_of_tag_only_on_its_branches(self):
        for branch, allowed in [("dev", ["v0.2.0-rc.1"]), ("release-0.2.0", ["v0.2.0", "v0.2.0-rc.1"]),
                                ("hotfix-0.2.0", []), ("main", []), ("feature/backend", []), ("my-release-1", [])]:
            self.branch(branch)
            for tag in ("v0.2.0", "v0.2.0-rc.1", "v0.2.0-hotfix"):
                with self.subTest(branch=branch, tag=tag):
                    self.assertEqual(self.check_tag(tag), tag in allowed)
            self.git("update-ref", "-d", f"refs/remotes/origin/{branch}")

    def test_hotfix(self):
        for version in ("0.2.0-hotfix", "0.2.0-hotfix.2"):
            self.version(version)
            self.commit()
            self.branch("hotfix-0.2.0")
            self.assertTrue(self.check_tag(f"v{version}"))
            self.assertFalse(self.check_tag("v0.2.0-hotfix.3"))

    def test_other_names_are_no_release(self):
        self.branch("release-0.2.0")
        for tag in ("0.2.0", "v0.2", "v0.2.0.1", "v00.2.0", "v0.2.0-rc", "v0.2.0-rc.01", "v0.2.0-beta", "v0.2.0-hotfix-rc.1",
                    "xv0.2.0"):
            with self.subTest(tag):
                self.assertFalse(self.check_tag(tag))

    def test_the_version_must_match_everywhere(self):
        for file in ("pom", "package", "lock", "lock_packages"):
            self.version("0.2.0", **{file: "0.1.1"})
            self.commit()
            self.branch("release-0.2.0")
            with self.subTest(file):
                self.assertFalse(self.check_tag("v0.2.0"))
                self.assertTrue(self.check_tag("v0.2.0-rc.1"))

    def test_a_commit_of_a_merged_branch_is_not_enough(self):
        self.git("checkout", "--quiet", "-b", "work")
        work = self.commit()
        self.git("checkout", "--quiet", "-B", "release", self.start)
        self.commit()
        self.git("merge", "--quiet", "--no-ff", "--message", "m", work)
        self.branch("release-0.2.0")
        self.assertTrue(self.check_tag("v0.2.0"))
        self.git("checkout", "--quiet", work)
        self.assertFalse(self.check_tag("v0.2.0"))

    def test_the_tag_must_be_on_the_commit_that_is_built(self):
        self.branch("release-0.2.0")
        self.git("tag", "v0.2.0", self.old)
        self.assertFalse(self.check_tag("v0.2.0", create=False))
        self.assertFalse(self.check_tag("v0.3.0", create=False))


class DownloadReleasedTest(RepositoryTest):

    def setUp(self):
        super().setUp()
        self.git("tag", "v0.1.1", self.old)
        for tag in ("v0.2.0", "v0.2.1", "v0.10.0-rc.1"):
            self.git("tag", tag, self.start)

    def download(self, **environment):
        # MSYS: Git Bash on Windows would take <tag>:<path> for a list of folders.
        return self.run_script(self.repository / "backend/ops/scan/download-released.sh", MSYS_NO_PATHCONV="1",
                               **environment)

    def check(self, version, **environment):
        result = self.download(**environment)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.split(), [f"{image}:{version}" for image in IMAGES] if version else [])
        self.assertEqual(len(self.calls("docker pull")), 2 if version else 0)

    def test_the_newest_release_that_is_published_completely(self):
        self.check("v0.2.1")
        self.check("v0.2.0", MISSING=":v0.2.1")
        self.check("v0.2.0", MISSING="-migrate:v0.2.1")
        self.check(None, MISSING=":v0.2.1 :v0.2.0")
        self.git("tag", "v0.2.1-hotfix", self.start)
        self.check("v0.2.1-hotfix")
        self.git("tag", "v0.10.0", self.start)
        self.check("v0.10.0")

    def test_any_other_error_is_red(self):
        result = self.download(OFFLINE="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")


class ScanTest(ScriptTest):

    def setUp(self):
        super().setUp()
        self.result("packages", {"components": [
            {"type": "library", "purl": f"pkg:{kind}/a/b@1"} for kind in ("deb", "maven") for _ in range(50)]})
        self.control("ubuntu:distro:ubuntu:26.04")
        self.found(1)
        self.found(2)

    def result(self, name, content):
        (self.folder / f"{name}.json").write_text(json.dumps(content), encoding="utf-8")

    def control(self, *namespaces):
        self.result("control", {"distro": {"name": "ubuntu", "version": "26.04"},
                                "matches": [
            {"vulnerability": {"namespace": n},
             "relatedVulnerabilities": [{"id": "CVE-1", "severity": "Critical", "namespace": "nvd:cpe"}]}
            for n in namespaces]})

    def found(self, number, *severities):
        self.result(f"found-{number}", {"distro": {"name": "ubuntu", "version": "26.04"}, "matches": [
            {"vulnerability": {"id": "CVE-1", "severity": s, "fix": {"state": "not-fixed"}},
             "artifact": {"name": "p", "version": "1"}} for s in severities]})

    def scan(self, **environment):
        return self.run_script(OPS / "scan/scan.sh", "localhost/mmm-app:ci", "localhost/mmm-migrate:ci", **environment)

    def test_both_allowed(self):
        result = self.scan()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("mmm-app:ci: allowed", result.stdout)
        self.assertIn("mmm-migrate:ci: allowed", result.stdout)

    def test_one_critical_in_any_image_is_red_and_both_are_reported(self):
        for number in (1, 2):
            self.found(number, "Critical")
            result = self.scan()
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stdout.count("NOT ALLOWED"), 1)
            self.assertEqual(result.stdout.count(": allowed"), 1)
            self.found(number)

    def test_a_scanner_without_a_result_is_red(self):
        for what in ("db update", "docker-archive:", "pkg:"):
            with self.subTest(what):
                self.assertNotEqual(self.scan(RUN_FAILS=what).returncode, 0)

    def test_a_database_that_does_not_know_the_system_is_red(self):
        self.control()
        self.assertEqual(self.scan().returncode, 1)

    def test_the_scanner_gets_only_what_it_needs(self):
        self.scan()
        runs = self.calls("docker run")
        self.assertEqual(len(runs), 5)
        for run in runs:
            for option in ("--read-only", "--cap-drop ALL", "--security-opt no-new-privileges"):
                self.assertIn(option, run)
            self.assertNotIn("docker.sock", run)
            self.assertNotIn("REGISTRY", run)
            self.assertEqual("--network none" in run, "db update" not in run)


del ScriptTest, RepositoryTest

if __name__ == "__main__":
    unittest.main()
