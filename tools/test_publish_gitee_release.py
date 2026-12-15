import contextlib
import hashlib
import io
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import ANY, patch

from publish_gitee_release import (
    GiteeApi,
    GiteePublishError,
    GiteeReleasePublisher,
    gitee_latest_release_tag,
    latest_release_tag,
    main,
    release_asset_names,
    release_files,
    select_latest_release_tag,
)


class FakeApi:
    def __init__(
        self,
        existing=False,
        attachments=None,
        upload_failures=0,
        fail_uploads=False,
        tag_lookup_none=False,
        create_missing_id_once=False,
        commit_ready_after=0,
        release_get_failures=0,
    ):
        self.existing = existing
        self.created = False
        self.attachments = attachments or []
        self.upload_failures = upload_failures
        self.fail_uploads = fail_uploads
        self.tag_lookup_none = tag_lookup_none
        self.create_missing_id_once = create_missing_id_once
        self.commit_ready_after = commit_ready_after
        self.commit_reads = 0
        self.release_get_failures = release_get_failures
        self.next_attachment_id = 100
        self.downloads = {}
        self.sleeps = []
        self.calls = []

    @property
    def token(self):
        return "test-secret"

    def request(self, method, path, fields=None, upload=None):
        self.calls.append((method, path, fields, upload.name if upload else None))
        if method == "GET" and path.startswith("/commits/"):
            self.commit_reads += 1
            if self.commit_reads <= self.commit_ready_after:
                raise GiteePublishError("missing", 404)
            return {"sha": path.rsplit("/", 1)[1]}
        if method == "GET" and path.startswith("/releases/tags/"):
            if self.release_get_failures > 0:
                self.release_get_failures -= 1
                raise GiteePublishError("temporary", 503)
            if self.tag_lookup_none:
                return None
            if not (self.existing or self.created):
                raise GiteePublishError("missing", 404)
            return {"id": 42, "tag_name": "v0.1.9-test.2"}
        if method == "POST" and path == "/releases":
            self.created = True
            if self.create_missing_id_once:
                self.create_missing_id_once = False
                return {}
            return {"id": 42}
        if method == "GET" and path.startswith("/releases/42/attach_files?"):
            return list(self.attachments)
        if method == "POST" and path == "/releases/42/attach_files" and upload:
            if self.fail_uploads:
                raise GiteePublishError("upload rejected")
            if self.upload_failures:
                self.upload_failures -= 1
                raise GiteePublishError("temporary upload error")
            attachment_id = self.next_attachment_id
            self.next_attachment_id += 1
            url = f"https://gitee.com/wangxs12/mcarplay/attach_files/{attachment_id}/download"
            self.attachments.append({"id": attachment_id, "name": upload.name, "browser_download_url": url})
            self.downloads[url] = upload.read_bytes()
            return {"id": attachment_id}
        if method == "DELETE" and path.startswith("/releases/42/attach_files/"):
            attachment_id = int(path.rsplit("/", 1)[1])
            self.attachments = [item for item in self.attachments if item["id"] != attachment_id]
            return None
        return {}

    def download_sha256(self, url, max_bytes=100_000_000):
        data = self.downloads.get(url)
        if data is None:
            raise GiteePublishError("attachment download unavailable")
        return hashlib.sha256(data).hexdigest(), len(data)


class FakeDownloadResponse:
    def __init__(self, status=200, headers=None, body=b""):
        self.status = status
        self.headers = headers or {}
        self._body = io.BytesIO(body)

    def read(self, limit=-1):
        return self._body.read(limit)

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


class FakeDownloadOpener:
    def __init__(self, responses):
        self.responses = list(responses)
        self.requests = []

    def __call__(self, request, timeout=None):
        self.requests.append(request.full_url)
        item = self.responses.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


class PublishGiteeReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.artifact_dir = Path(self.temporary.name)
        self.apk = self.artifact_dir / "mcarplay-0.1.9.apk"
        self.apk.write_bytes(b"signed release apk")
        self.checksums = self.artifact_dir / "SHA256SUMS.txt"
        self.checksums.write_text(f"{hashlib.sha256(self.apk.read_bytes()).hexdigest()}  ./{self.apk.name}\n")
        self.certificate = self.artifact_dir / "signing-certificate.txt"
        self.certificate.write_text("Signer #1 certificate SHA-256 digest: " + "a" * 64 + "\n")

    def tearDown(self):
        self.temporary.cleanup()

    def test_requires_three_valid_signed_release_assets_and_matching_sha(self):
        self.assertEqual(
            [self.apk, self.checksums, self.certificate],
            release_files(self.artifact_dir, "v0.1.9-test.2", "test-secret"),
        )
        self.checksums.write_text("0" * 64 + "  mcarplay-0.1.9.apk\n")
        with self.assertRaisesRegex(GiteePublishError, "SHA256SUMS"):
            release_files(self.artifact_dir, "v0.1.9", "test-secret")

    def test_refuses_token_in_any_published_asset(self):
        self.apk.write_bytes(b"signed test-secret release apk")
        with self.assertRaisesRegex(GiteePublishError, "appears in a release asset"):
            release_files(self.artifact_dir, "v0.1.9", "test-secret")

    def test_creates_release_and_uploads_apk_checksums_and_certificate(self):
        api = FakeApi()
        notes = "# mcarplay v0.1.9-test.2\n\nEnglish\n\n中文\n"
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish("v0.1.9-test.2", "deadbeef", notes, self.artifact_dir)

        create = next(call for call in api.calls if call[0] == "POST" and call[1] == "/releases")
        self.assertEqual("true", create[2]["prerelease"])
        self.assertEqual("deadbeef", create[2]["target_commitish"])
        self.assertEqual("mcarplay v0.1.9-test.2 (test)", create[2]["name"])
        self.assertEqual(notes, create[2]["body"])
        uploads = [call[3] for call in api.calls if call[0] == "POST" and call[3]]
        self.assertEqual([self.apk.name, self.checksums.name, self.certificate.name], uploads)
        self.assertEqual(6, len([call for call in api.calls if call[0] == "GET" and "attach_files?" in call[1]]))

    def test_replaces_mismatched_attachment_only_after_new_file_is_uploaded_and_verified(self):
        old_url = "https://gitee.com/wangxs12/mcarplay/attach_files/8/download"
        api = FakeApi(
            existing=True,
            attachments=[
                {"id": 8, "name": self.apk.name, "browser_download_url": old_url},
                {"id": 9, "name": "unrelated.txt", "browser_download_url": "https://gitee.com/x"},
            ],
        )
        api.downloads[old_url] = b"old signed artifact"
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )

        self.assertIn(("PATCH", "/releases/42", ANY, None), api.calls)
        self.assertIn(("DELETE", "/releases/42/attach_files/8", None, None), api.calls)
        self.assertNotIn(("DELETE", "/releases/42/attach_files/9", None, None), api.calls)
        upload_index = api.calls.index(("POST", "/releases/42/attach_files", None, self.apk.name))
        delete_index = api.calls.index(("DELETE", "/releases/42/attach_files/8", None, None))
        self.assertLess(upload_index, delete_index)

    def test_skips_assets_only_after_matching_remote_sha256_and_size(self):
        paths = [self.apk, self.checksums, self.certificate]
        attachments = []
        api = FakeApi(existing=True)
        for attachment_id, path in enumerate(paths, start=8):
            url = f"https://gitee.com/wangxs12/mcarplay/attach_files/{attachment_id}/download"
            attachments.append({"id": attachment_id, "name": path.name, "browser_download_url": url})
            api.downloads[url] = path.read_bytes()
        api.attachments = attachments

        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )

        self.assertFalse(any(call[0] == "POST" and call[3] for call in api.calls))
        self.assertFalse(any(call[0] == "DELETE" for call in api.calls))

    def test_retries_uploads_a_bounded_number_of_times(self):
        api = FakeApi(upload_failures=2)
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )

        uploads = [call for call in api.calls if call[0] == "POST" and call[3]]
        self.assertEqual(5, len(uploads))

    def test_exhausted_upload_retries_fail_closed_and_preserve_old_asset(self):
        old_url = "https://gitee.com/wangxs12/mcarplay/attach_files/8/download"
        old = {"id": 8, "name": self.apk.name, "browser_download_url": old_url}
        api = FakeApi(existing=True, attachments=[old], fail_uploads=True)
        api.downloads[old_url] = b"old signed artifact"

        with self.assertRaisesRegex(GiteePublishError, "after 3 attempts"):
            GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
                "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
            )

        self.assertEqual([old], api.attachments)
        self.assertEqual(3, len([call for call in api.calls if call[0] == "POST" and call[3] == self.apk.name]))

    def test_creates_release_when_tag_lookup_returns_empty_200(self):
        api = FakeApi(tag_lookup_none=True)
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )

        self.assertTrue(any(call[0] == "POST" and call[1] == "/releases" for call in api.calls))

    def test_rereads_release_when_create_returns_no_id(self):
        api = FakeApi(create_missing_id_once=True)
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )

        self.assertEqual(1, len([call for call in api.calls if call[0] == "POST" and call[1] == "/releases"]))
        self.assertGreaterEqual(
            len([call for call in api.calls if call[0] == "GET" and call[1].startswith("/releases/tags/")]),
            2,
        )
        self.assertTrue(any(call[0] == "POST" and call[3] == self.apk.name for call in api.calls))

    def test_waits_for_delayed_mirror_commit_before_creating_release(self):
        api = FakeApi(commit_ready_after=2)
        sleeps = []
        with patch("publish_gitee_release.MIRROR_WAIT_ATTEMPTS", 4), patch(
            "publish_gitee_release.MIRROR_WAIT_INTERVAL_SECONDS", 0
        ):
            GiteeReleasePublisher(api, sleeper=sleeps.append).publish(
                "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
            )

        self.assertEqual(2, len(sleeps))
        self.assertEqual(3, api.commit_reads)
        self.assertTrue(any(call[0] == "POST" and call[1] == "/releases" for call in api.calls))

    def test_mirror_wait_times_out_before_creating_release(self):
        api = FakeApi(commit_ready_after=99)
        sleeps = []
        with patch("publish_gitee_release.MIRROR_WAIT_ATTEMPTS", 3), patch(
            "publish_gitee_release.MIRROR_WAIT_INTERVAL_SECONDS", 0
        ):
            with self.assertRaisesRegex(GiteePublishError, "unavailable after 3 rounds"):
                GiteeReleasePublisher(api, sleeper=sleeps.append).publish(
                    "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
                )

        self.assertEqual(2, len(sleeps))
        self.assertFalse(any(call[0] == "POST" and call[1] == "/releases" for call in api.calls))

    def test_broken_same_name_attachment_does_not_block_replacement(self):
        old_url = "https://gitee.com/wangxs12/mcarplay/attach_files/8/download"
        api = FakeApi(
            existing=True,
            attachments=[{"id": 8, "name": self.apk.name, "browser_download_url": old_url}],
        )
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )

        self.assertTrue(any(call[0] == "POST" and call[3] == self.apk.name for call in api.calls))
        self.assertIn(("DELETE", "/releases/42/attach_files/8", None, None), api.calls)

    def test_download_validates_initial_url_and_every_redirect_hop(self):
        api = GiteeApi("test-secret")
        with self.assertRaisesRegex(GiteePublishError, "untrusted"):
            api.download_sha256("https://attacker.invalid/file")

        foreign = FakeDownloadOpener(
            [
                FakeDownloadResponse(302, {"Location": "https://attacker.invalid/file"}),
                FakeDownloadResponse(200, body=b"payload"),
            ]
        )
        api = GiteeApi("test-secret", download_opener=foreign)
        with self.assertRaisesRegex(GiteePublishError, "untrusted"):
            api.download_sha256("https://gitee.com/file")

        trusted = FakeDownloadOpener(
            [
                FakeDownloadResponse(302, {"Location": "https://foruda.gitee.com/file"}),
                FakeDownloadResponse(200, body=b"payload"),
            ]
        )
        api = GiteeApi("test-secret", download_opener=trusted)
        digest, size = api.download_sha256("https://gitee.com/file")
        self.assertEqual(hashlib.sha256(b"payload").hexdigest(), digest)
        self.assertEqual(7, size)

        token_redirect = FakeDownloadOpener(
            [FakeDownloadResponse(302, {"Location": "https://gitee.com/file?access_token=abc"})]
        )
        api = GiteeApi("test-secret", download_opener=token_redirect)
        with self.assertRaisesRegex(GiteePublishError, "untrusted"):
            api.download_sha256("https://gitee.com/file")

        looping = FakeDownloadOpener(
            [FakeDownloadResponse(302, {"Location": "https://gitee.com/again"}) for _ in range(10)]
        )
        api = GiteeApi("test-secret", download_opener=looping)
        with self.assertRaisesRegex(GiteePublishError, "redirect limit"):
            api.download_sha256("https://gitee.com/file")

    def test_retries_transient_release_reads_and_fails_closed_when_exhausted(self):
        api = FakeApi(release_get_failures=2)
        GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
            "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
        )
        self.assertEqual(
            3,
            len([call for call in api.calls if call[0] == "GET" and call[1].startswith("/releases/tags/")]),
        )

        api = FakeApi(release_get_failures=99)
        with self.assertRaisesRegex(GiteePublishError, "after 3 attempts"):
            GiteeReleasePublisher(api, sleeper=lambda _: None).publish(
                "v0.1.9-test.2", "deadbeef", "# mcarplay v0.1.9-test.2\n\nnotes", self.artifact_dir
            )

    def test_upload_uses_query_token_and_long_timeout(self):
        requests = []

        class Response:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, limit):
                return b'{"id": 1}'

        def accept(request, timeout):
            requests.append((request, timeout))
            return Response()

        upload = self.artifact_dir / "upload.bin"
        upload.write_bytes(b"payload")
        api = GiteeApi("test-secret", opener=accept)
        api.request("POST", "/releases/42/attach_files", upload=upload)

        request, timeout = requests[0]
        self.assertIn("access_token=test-secret", request.full_url)
        self.assertNotIn(b"test-secret", request.data)
        self.assertEqual(600, timeout)

    def test_http_error_body_is_reported_without_token(self):
        def too_large(request, timeout):
            raise urllib.error.HTTPError(
                request.full_url,
                413,
                "Too Large",
                {},
                io.BytesIO(b"payload rejected access_token=test-secret"),
            )

        api = GiteeApi("test-secret", opener=too_large)
        with self.assertRaises(GiteePublishError) as raised:
            api.request("GET", "/releases")
        self.assertIn("413", str(raised.exception))
        self.assertNotIn("test-secret", str(raised.exception))

    def test_missing_token_fails_closed(self):
        with self.assertRaisesRegex(GiteePublishError, "GITEE_TOKEN is required"):
            GiteeApi("")

    def test_http_errors_do_not_echo_token_from_api_url(self):
        def forbidden(request, timeout):
            raise urllib.error.HTTPError(request.full_url, 403, "Forbidden", {}, None)

        api = GiteeApi("test-secret", opener=forbidden)
        with self.assertRaises(GiteePublishError) as raised:
            api.request("GET", "/releases")
        self.assertEqual(403, raised.exception.status)
        self.assertNotIn("test-secret", str(raised.exception))

    def test_gitee_access_token_uses_api_documented_query_or_form_location(self):
        requests = []

        class Response:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, limit):
                return b"{}"

        def accept(request, timeout):
            requests.append(request)
            return Response()

        api = GiteeApi("test-secret", opener=accept)
        api.request("GET", "/releases")
        api.request("POST", "/releases", {"tag_name": "v0.1.9"})

        self.assertIn("access_token=test-secret", requests[0].full_url)
        self.assertNotIn("test-secret", requests[1].full_url)
        self.assertIn(b"access_token=test-secret", requests[1].data)


class FakeGitResult:
    def __init__(self, stdout="", returncode=0):
        self.stdout = stdout
        self.returncode = returncode


def fake_git_runner(stdout="", returncode=0):
    def run(args, **kwargs):
        return FakeGitResult(stdout, returncode)

    return run


class LatestReleaseTagTest(unittest.TestCase):
    def test_select_latest_release_tag_orders_versions_and_prefers_release(self):
        self.assertEqual(select_latest_release_tag(["v0.1.8", "v0.1.9-test.4", "v0.1.9"]), "v0.1.9")
        self.assertEqual(select_latest_release_tag(["v0.1.9-test.9", "v0.1.9-test.10"]), "v0.1.9-test.10")
        self.assertEqual(select_latest_release_tag(["v0.1.9", "v0.2.0-test.1"]), "v0.2.0-test.1")
        with self.assertRaisesRegex(GiteePublishError, "no app release tag"):
            select_latest_release_tag(["latest", "v1.2"])

    def test_falls_back_to_gitee_tags_when_github_is_unreachable(self):
        def unreachable(request, timeout):
            raise urllib.error.URLError("timed out")

        stdout = (
            "aaa\trefs/tags/v0.1.9-test.3\n"
            "bbb\trefs/tags/v0.1.9-test.4\n"
            "ccc\trefs/tags/v0.1.9-test.4^{}\n"
        )
        self.assertEqual(latest_release_tag(unreachable, fake_git_runner(stdout)), "v0.1.9-test.4")

    def test_gitee_fallback_rejects_failed_git_and_empty_tags(self):
        with self.assertRaisesRegex(GiteePublishError, "could not be listed"):
            gitee_latest_release_tag(fake_git_runner("", returncode=128))
        with self.assertRaisesRegex(GiteePublishError, "no app release tag"):
            gitee_latest_release_tag(fake_git_runner(""))

    def test_reports_both_sources_when_every_lookup_fails(self):
        def unreachable(request, timeout):
            raise urllib.error.URLError("timed out")

        with self.assertRaisesRegex(GiteePublishError, "GitHub releases feed could not be read: timed out; Gitee fallback failed"):
            latest_release_tag(unreachable, fake_git_runner(""))

    def test_uses_newest_app_release_tag_from_atom_feed(self):
        feed = (
            b'<?xml version="1.0" encoding="UTF-8"?>'
            b'<feed xmlns="http://www.w3.org/2005/Atom">'
            b'<entry><link rel="alternate" href="https://github.com/wangxso/mcarplay/releases/tag/v0.1.9-test.5"/></entry>'
            b'<entry><link rel="alternate" href="https://github.com/wangxso/mcarplay/releases/tag/v0.1.9-test.4"/></entry>'
            b"</feed>"
        )
        opener = FakeDownloadOpener([FakeDownloadResponse(body=feed)])
        self.assertEqual(latest_release_tag(opener), "v0.1.9-test.5")
        self.assertEqual(opener.requests, ["https://github.com/wangxso/mcarplay/releases.atom"])

    def test_ignores_non_release_links_and_fails_without_a_tag(self):
        feed = (
            b'<feed xmlns="http://www.w3.org/2005/Atom">'
            b'<entry><link rel="alternate" href="https://github.com/wangxso/mcarplay/releases/tag/not-a-release"/></entry>'
            b"</feed>"
        )
        opener = FakeDownloadOpener([FakeDownloadResponse(body=feed)])
        with self.assertRaisesRegex(GiteePublishError, "no app release tag"):
            latest_release_tag(opener, fake_git_runner(""))

    def test_rejects_invalid_feed(self):
        opener = FakeDownloadOpener([FakeDownloadResponse(body=b"not xml")])
        with self.assertRaisesRegex(GiteePublishError, "invalid"):
            latest_release_tag(opener, fake_git_runner(""))


class PublishedCheckTest(unittest.TestCase):
    def test_check_published_requires_every_asset_on_gitee(self):
        names = release_asset_names("v0.1.9-test.4")
        self.assertEqual(names, ["mcarplay-0.1.9.apk", "SHA256SUMS.txt", "signing-certificate.txt"])
        complete = FakeApi(existing=True, attachments=[{"id": index, "name": name} for index, name in enumerate(names, 1)])
        self.assertTrue(GiteeReleasePublisher(complete, sleeper=lambda _: None).is_published("v0.1.9-test.4"))
        partial = FakeApi(existing=True, attachments=[{"id": 1, "name": names[0]}])
        self.assertFalse(GiteeReleasePublisher(partial, sleeper=lambda _: None).is_published("v0.1.9-test.4"))
        missing = FakeApi(existing=False, tag_lookup_none=True)
        self.assertFalse(GiteeReleasePublisher(missing, sleeper=lambda _: None).is_published("v0.1.9-test.4"))

    def test_rejects_invalid_tag_for_asset_names(self):
        with self.assertRaisesRegex(GiteePublishError, "Release tag"):
            release_asset_names("latest")

    def test_main_latest_tag_prints_tag_without_token(self):
        output = io.StringIO()
        with patch("publish_gitee_release.latest_release_tag", return_value="v0.1.9-test.4"):
            with contextlib.redirect_stdout(output):
                self.assertEqual(main(["--latest-tag"]), 0)
        self.assertEqual(output.getvalue().strip(), "v0.1.9-test.4")

    def test_main_check_published_exit_codes(self):
        output = io.StringIO()
        with patch.dict("os.environ", {"GITEE_TOKEN": "test-secret"}):
            with patch("publish_gitee_release.GiteeReleasePublisher.is_published", return_value=True):
                with contextlib.redirect_stdout(output):
                    self.assertEqual(main(["--tag", "v0.1.9-test.4", "--check-published"]), 0)
            with patch("publish_gitee_release.GiteeReleasePublisher.is_published", return_value=False):
                with contextlib.redirect_stdout(output):
                    self.assertEqual(main(["--tag", "v0.1.9-test.4", "--check-published"]), 1)


if __name__ == "__main__":
    unittest.main()
