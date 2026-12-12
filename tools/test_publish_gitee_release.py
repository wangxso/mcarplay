import hashlib
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import ANY

from publish_gitee_release import GiteeApi, GiteePublishError, GiteeReleasePublisher, release_files


class FakeApi:
    def __init__(self, existing=False, attachments=None, upload_failures=0, fail_uploads=False):
        self.existing = existing
        self.attachments = attachments or []
        self.upload_failures = upload_failures
        self.fail_uploads = fail_uploads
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
            return {"sha": path.rsplit("/", 1)[1]}
        if method == "GET" and path.startswith("/releases/tags/"):
            if not self.existing:
                raise GiteePublishError("missing", 404)
            return {"id": 42, "tag_name": "v0.1.9-test.2"}
        if method == "POST" and path == "/releases":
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


if __name__ == "__main__":
    unittest.main()
