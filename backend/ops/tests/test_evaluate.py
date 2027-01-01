"""Rules of the vulnerability scan: python3 -m unittest discover -s ops/tests (in backend)"""
import contextlib
import datetime
import io
import json
import pathlib
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
sys.path.insert(0, str(pathlib.Path(__file__).parents[1] / "scan"))
import evaluate  # noqa: E402

TODAY = datetime.date(2027, 1, 1)


def match(severity, fix="not-fixed", nvd=None, identifier="CVE-1", package="p", aliases=()):
    related = [{"id": a, "severity": "Unknown", "namespace": "nvd:cpe"} for a in aliases]
    if nvd:
        related.append({"id": identifier, "severity": nvd, "namespace": "nvd:cpe"})
    return {"vulnerability": {"id": identifier, "severity": severity, "namespace": "ubuntu:distro:ubuntu:26.04",
                              "fix": {"state": fix, "versions": ["2"] if fix == "fixed" else []}},
            "relatedVulnerabilities": related, "artifact": {"name": package, "version": "1"}}


def exception(days, identifier="CVE-1", package="p", reason="not used", since=0):
    """Ends in so many days, and began so many days ago."""
    return {"id": identifier, "package": package, "reason": reason,
            "accepted": str(TODAY - datetime.timedelta(days=since)), "expires": str(TODAY + datetime.timedelta(days=days))}


def control(namespace="ubuntu:distro:ubuntu:26.04", name="ubuntu", version="26.04", nvd="Critical", source="nvd:cpe"):
    return {"distro": {"name": name, "version": version},
            "matches": [{"vulnerability": {"namespace": namespace},
                         "relatedVulnerabilities": [{"id": "CVE-1", "severity": nvd, "namespace": source}]}]
            if namespace else []}


class EvaluateTest(unittest.TestCase):

    def evaluate(self, matches, exceptions=(), java=50, packages=50, system=("ubuntu", "26.04"), control_results=None):
        with tempfile.TemporaryDirectory() as folder:
            files = []
            for content in ({"matches": matches, "distro": {"name": system[0], "version": system[1]}},
                            {"components": [{"type": "library", "purl": "pkg:maven/a/b@1"}] * java
                             + [{"type": "library", "purl": f"pkg:{evaluate.PACKAGES[system[0]]}/a/b@1"}] * packages
                             + [{"type": "file"}] * 99},
                            control_results or control(), list(exceptions)):
                files.append(pathlib.Path(folder, f"{len(files)}.json"))
                files[-1].write_text(json.dumps(content), encoding="utf-8")
            report = io.StringIO()
            with contextlib.redirect_stdout(report):
                result = evaluate.main("app", *files, TODAY)
            return result, report.getvalue()

    def check(self, allowed, *args, **kwargs):
        result, report = self.evaluate(*args, **kwargs)
        self.assertEqual(result, 0 if allowed else 1, report)
        self.assertIn(": allowed" if allowed else ": NOT ALLOWED", report)
        return report

    def test_severity_and_fix_decide(self):
        for allowed, *what in [(False, "Critical", "fixed"), (False, "Critical", "not-fixed"),
                               (False, "Critical", "wont-fix"), (False, "High", "fixed"), (True, "High", "not-fixed"),
                               (True, "High", "wont-fix"), (True, "Medium", "fixed"), (True, "Low", "fixed"),
                               (True, "Unknown", "fixed")]:
            with self.subTest(what):
                self.check(allowed, [match(*what)])
        self.check(True, [])

    def test_critical_in_nvd_counts_as_soon_as_there_is_a_fix(self):
        for severity in ("High", "Medium", "Low", "Negligible", "Unknown"):
            with self.subTest(severity):
                self.assertIn("critical in NVD", self.check(False, [match(severity, "fixed", nvd="Critical")]))
                self.assertIn("critical in NVD", self.check(True, [match(severity, "not-fixed", nvd="Critical")]))
        self.check(True, [match("Medium", "fixed", nvd="High")])

    def test_critical_in_nvd_stands_at_the_top(self):
        report = self.check(True, [match("High", identifier="CVE-1"), match("Low", nvd="Critical", identifier="CVE-2")])
        self.assertLess(report.index("CVE-2"), report.index("CVE-1"))

    def test_not_allowed_wins_when_a_vulnerability_comes_twice(self):
        pair = [match("High"), match("High", "fixed")]
        self.check(False, pair)
        self.check(False, pair[::-1])
        self.check(True, pair, [exception(30)])

    def test_exception_for_a_high_one(self):
        high = [match("High", "fixed")]
        self.check(True, high, [exception(0)])
        self.check(True, high, [exception(90)])
        self.check(True, high, [exception(10, since=80)])
        self.check(False, high, [exception(-1, since=1)])
        for too_long in (exception(91), exception(10, since=81)):
            with self.assertRaisesRegex(ValueError, "longer than 90 days"):
                self.evaluate(high, [too_long])
        with self.assertRaisesRegex(ValueError, "in the future"):
            self.evaluate(high, [exception(5, since=-1)])

    def test_exception_for_a_critical_one_is_short(self):
        for critical in (match("Critical"), match("Critical", "fixed"), match("Medium", "fixed", nvd="Critical"),
                         match("High", "fixed", nvd="Critical")):
            with self.subTest(critical):
                self.check(True, [critical], [exception(0)])
                self.assertIn("not used", self.check(True, [critical], [exception(14)]))
                self.assertIn("at most 14 days", self.check(False, [critical], [exception(15)]))
                # It must not become valid by itself when the end comes closer.
                self.assertIn("at most 14 days", self.check(False, [critical], [exception(3, since=12)]))
                self.assertIn("expired", self.check(False, [critical], [exception(-1, since=1)]))

    def test_exception_counts_only_for_its_vulnerability_and_package(self):
        high = match("High", "fixed")
        self.check(False, [high], [exception(5, package="q")])
        self.check(False, [high], [exception(5, identifier="CVE-2")])
        self.check(False, [high, match("High", "fixed", identifier="CVE-2")], [exception(5)])
        self.check(True, [match("High", "fixed", identifier="GHSA-1", aliases=["CVE-1"])], [exception(5)])
        self.assertIn("Exception without a match", self.check(True, [], [exception(5)]))

    def test_incomplete_exceptions_stop_the_scan(self):
        for wrong in ([exception(5, reason=" ")], [{"id": "CVE-1"}], [exception(5)] * 2,
                      [exception(5) | {"expires": "soon"}], [exception(5) | {"more": "x"}]):
            with self.subTest(wrong), self.assertRaises(ValueError):
                self.evaluate([], wrong)

    def test_too_few_packages_are_no_result(self):
        for count in ({"java": 9}, {"packages": 9}):
            with self.subTest(count), self.assertRaisesRegex(ValueError, "only 9 packages"):
                self.evaluate([], **count)

    def test_a_scanner_without_severities_of_nvd_is_no_result(self):
        for wrong in ({"nvd": "High"}, {"source": "other"}):
            with self.subTest(wrong), self.assertRaisesRegex(ValueError, "no severities of NVD"):
                self.evaluate([], control_results=control(**wrong))

    def test_an_unknown_version_of_the_system_is_no_result(self):
        for system, namespace in [(("ubuntu", "31.04"), None), (("ubuntu", "31.04"), "ubuntu:distro:ubuntu:26.04"),
                                  (("alpine", "3.99.1"), "alpine:distro:alpine:3.9"),
                                  (("alpine", "3.24.4"), "nvd:cpe")]:
            with self.subTest(system), self.assertRaisesRegex(ValueError, "does not know"):
                self.evaluate([], system=system, control_results=control(namespace, *system))
        with self.assertRaisesRegex(ValueError, "another system"):
            self.evaluate([], system=("ubuntu", "31.04"))
        self.check(True, [], system=("alpine", "3.24.4"),
                   control_results=control("alpine:distro:alpine:3.24", "alpine", "3.24.4"))

    def test_the_control_is_a_package_of_the_same_system(self):
        with tempfile.TemporaryDirectory() as folder:
            file = pathlib.Path(folder, "found.json")
            file.write_text(json.dumps(control(None, "alpine", "3.24.4")), encoding="utf-8")
            self.assertEqual(evaluate.control(file), "pkg:apk/alpine/openssl@0.1?distro=alpine-3.24.4")
            for name, version in (("", ""), ("debian", "13"), ("alpine", "3.24 --config=x"), ("ubuntu", "")):
                file.write_text(json.dumps(control(None, name, version)), encoding="utf-8")
                with self.subTest(name), self.assertRaises(ValueError):
                    evaluate.control(file)

    def test_names_of_others_do_not_change_the_report(self):
        report = self.check(False, [match("High", "fixed", package="a|b`<img>\n#")])
        self.assertIn("a?b??img???", report)

    def test_the_exceptions_in_use_are_valid(self):
        evaluate.read_exceptions(pathlib.Path(evaluate.__file__).with_name("exceptions.json"),
                                 datetime.datetime.now(datetime.timezone.utc).date())


if __name__ == "__main__":
    unittest.main()
