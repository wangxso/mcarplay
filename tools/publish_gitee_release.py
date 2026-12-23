#!/usr/bin/env python3
"""Publish the already signed GitHub release files to the Gitee mirror."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Callable


OWNER = "wangxs12"
GITHUB_OWNER = "wangxso"
REPOSITORY = "mcarplay"
API_ROOT = f"https://gitee.com/api/v5/repos/{OWNER}/{REPOSITORY}"
GITEE_REPO_URL = f"https://gitee.com/{OWNER}/{REPOSITORY}"
GITHUB_RELEASES_ATOM = f"https://github.com/{GITHUB_OWNER}/{REPOSITORY}/releases.atom"
ATOM_NS = "{http://www.w3.org/2005/Atom}"
MAX_APK_BYTES = 100_000_000
MAX_RESPONSE_BYTES = 1_048_576
MAX_REMOTE_ASSET_BYTES = MAX_APK_BYTES
RETRY_ATTEMPTS = 3
RETRY_BASE_DELAY_SECONDS = 1
API_TIMEOUT_SECONDS = 30
UPLOAD_TIMEOUT_SECONDS = 600
MIRROR_WAIT_ATTEMPTS = 30
MIRROR_WAIT_INTERVAL_SECONDS = 20
MAX_DOWNLOAD_REDIRECTS = 5
REDIRECT_STATUSES = {301, 302, 303, 307, 308}
RETRYABLE_HTTP_STATUSES = {408, 425, 429, 500, 502, 503, 504}
RELEASE_TAG = re.compile(r"v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:-test\.(0|[1-9][0-9]*))?\Z")


class GiteePublishError(RuntimeError):
    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request: Any, fp: Any, code: int, message: str, headers: Any, new_url: str) -> None:
        return None


class GiteeApi:
    def __init__(
        self,
        token: str,
        opener: Callable[..., Any] | None = None,
        download_opener: Callable[..., Any] | None = None,
    ):
        if not token:
            raise GiteePublishError("GITEE_TOKEN is required")
        self._token = token
        safe_opener = urllib.request.build_opener(_NoRedirectHandler()).open
        self._opener = opener or safe_opener
        self._download_opener = download_opener or opener or safe_opener

    @property
    def token(self) -> str:
        return self._token

    def request(
        self,
        method: str,
        path: str,
        fields: dict[str, str] | None = None,
        upload: Path | None = None,
    ) -> Any:
        endpoint, separator, existing_query = path.partition("?")
        query_parts = []
        if separator:
            query_parts.append(existing_query)
        form_fields = dict(fields or {})
        if upload is not None:
            # Gitee documents access_token as a query parameter; keep it out of the multipart body.
            query_parts.append(urllib.parse.urlencode({"access_token": self._token}))
        elif upload is None and fields is None and method in {"GET", "DELETE"}:
            query_parts.append(urllib.parse.urlencode({"access_token": self._token}))
        else:
            form_fields["access_token"] = self._token
        query_text = "&".join(query_parts)
        url = f"{API_ROOT}{endpoint}" + (f"?{query_text}" if query_text else "")
        headers = {"Accept": "application/json", "User-Agent": "mcarplay-gitee-release-publisher"}
        data: bytes | None = None
        if upload is not None:
            boundary = f"mcarplay-{uuid.uuid4().hex}"
            filename = upload.name
            content = upload.read_bytes()
            chunks = []
            for name, value in form_fields.items():
                chunks.extend(
                    (
                        f"--{boundary}\r\n".encode(),
                        f'Content-Disposition: form-data; name="{name}"\r\n\r\n'.encode(),
                        value.encode(),
                        b"\r\n",
                    )
                )
            chunks.extend(
                (
                    f"--{boundary}\r\n".encode(),
                    f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'.encode(),
                    b"Content-Type: application/octet-stream\r\n\r\n",
                    content,
                    f"\r\n--{boundary}--\r\n".encode(),
                )
            )
            data = b"".join(chunks)
            headers["Content-Type"] = f"multipart/form-data; boundary={boundary}"
        elif form_fields:
            data = urllib.parse.urlencode(form_fields).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"

        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        timeout = UPLOAD_TIMEOUT_SECONDS if upload is not None else API_TIMEOUT_SECONDS
        try:
            with self._opener(request, timeout=timeout) as response:
                body = response.read(MAX_RESPONSE_BYTES + 1)
        except urllib.error.HTTPError as error:
            detail = ""
            try:
                raw = error.read(4096).decode("utf-8", "replace").strip()
            except Exception:
                raw = ""
            if raw:
                raw = raw.replace(self._token, "***")
                raw = re.sub(r"access_token=[^&\s\"']+", "access_token=***", raw)
                detail = f": {raw[:500]}"
            raise GiteePublishError(f"Gitee API {method} failed with HTTP {error.code}{detail}", error.code) from None
        except (urllib.error.URLError, TimeoutError, OSError):
            raise GiteePublishError(f"Gitee API {method} failed due to a network error") from None
        if len(body) > MAX_RESPONSE_BYTES:
            raise GiteePublishError("Gitee API returned an oversized response")
        if not body:
            return None
        try:
            return json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            raise GiteePublishError("Gitee API returned invalid JSON") from None

    def download_sha256(self, url: str, max_bytes: int = MAX_REMOTE_ASSET_BYTES) -> tuple[str, int]:
        current = url
        for _ in range(MAX_DOWNLOAD_REDIRECTS + 1):
            self._validate_attachment_url(current)
            request = urllib.request.Request(
                current,
                headers={"Accept": "application/octet-stream", "User-Agent": "mcarplay-gitee-release-publisher"},
            )
            try:
                with self._download_opener(request, timeout=30) as response:
                    status = getattr(response, "status", 200)
                    if status in REDIRECT_STATUSES:
                        current = self._redirect_url(current, response.headers.get("Location"))
                        continue
                    return self._hash_response(response, max_bytes)
            except urllib.error.HTTPError as error:
                if error.code in REDIRECT_STATUSES:
                    current = self._redirect_url(current, error.headers.get("Location"))
                    continue
                raise GiteePublishError(f"Gitee attachment download failed with HTTP {error.code}", error.code) from None
            except GiteePublishError:
                raise
            except (urllib.error.URLError, TimeoutError, OSError):
                raise GiteePublishError("Gitee attachment download failed due to a network error") from None
        raise GiteePublishError("Gitee attachment download exceeded the redirect limit")

    def _validate_attachment_url(self, url: str) -> None:
        parsed = urllib.parse.urlsplit(url)
        query_names = {key.lower() for key, _ in urllib.parse.parse_qsl(parsed.query, keep_blank_values=True)}
        if (
            parsed.scheme != "https"
            or (parsed.hostname or "").lower() not in {"gitee.com", "foruda.gitee.com"}
            or parsed.username is not None
            or parsed.password is not None
            or parsed.port not in {None, 443}
            or "access_token" in query_names
            or self._token in url
            or parsed.fragment
        ):
            raise GiteePublishError("Gitee attachment download URL is untrusted")

    def _redirect_url(self, current: str, location: str | None) -> str:
        if not location:
            raise GiteePublishError("Gitee attachment redirect is missing Location")
        redirected = urllib.parse.urljoin(current, location)
        self._validate_attachment_url(redirected)
        return redirected

    @staticmethod
    def _hash_response(response: Any, max_bytes: int) -> tuple[str, int]:
        digest = hashlib.sha256()
        size = 0
        while True:
            block = response.read(65_536)
            if not block:
                break
            size += len(block)
            if size > min(max_bytes, MAX_REMOTE_ASSET_BYTES):
                raise GiteePublishError("Gitee attachment exceeds the verification size limit")
            digest.update(block)
        return digest.hexdigest(), size


def _release_tag_key(match: re.Match[str]) -> tuple[int, int, int, int, int]:
    major, minor, patch = (int(match.group(index)) for index in (1, 2, 3))
    if match.group(4) is None:
        return (major, minor, patch, 1, 0)
    return (major, minor, patch, 0, int(match.group(4)))


def select_latest_release_tag(tags: list[str]) -> str:
    """Pick the highest vX.Y.Z / vX.Y.Z-test.N tag; a release beats its test builds."""
    matches = [match for match in (RELEASE_TAG.fullmatch(tag) for tag in tags) if match]
    if not matches:
        raise GiteePublishError("no app release tag found")
    return max(matches, key=_release_tag_key).group(0)


def _github_latest_release_tag(opener: Callable[..., Any] | None = None) -> str:
    safe_opener = opener or urllib.request.urlopen
    request = urllib.request.Request(
        GITHUB_RELEASES_ATOM,
        headers={"Accept": "application/atom+xml", "User-Agent": "mcarplay-gitee-release-publisher"},
    )
    try:
        with safe_opener(request, timeout=API_TIMEOUT_SECONDS) as response:
            body = response.read(MAX_RESPONSE_BYTES + 1)
    except urllib.error.HTTPError as error:
        raise GiteePublishError(f"GitHub releases feed returned HTTP {error.code}") from None
    except urllib.error.URLError as error:
        raise GiteePublishError(f"GitHub releases feed could not be read: {error.reason}") from None
    except (TimeoutError, OSError) as error:
        raise GiteePublishError(f"GitHub releases feed could not be read: {error}") from None
    if len(body) > MAX_RESPONSE_BYTES:
        raise GiteePublishError("GitHub releases feed is oversized")
    try:
        root = ET.fromstring(body)
    except ET.ParseError:
        raise GiteePublishError("GitHub releases feed is invalid") from None
    for entry in root.findall(f"{ATOM_NS}entry"):
        link = entry.find(f"{ATOM_NS}link")
        href = link.get("href", "") if link is not None else ""
        match = re.search(r"/releases/tag/([^/?#]+)\Z", href)
        if not match:
            continue
        tag = urllib.parse.unquote(match.group(1))
        if RELEASE_TAG.fullmatch(tag):
            return tag
    raise GiteePublishError("GitHub releases feed has no app release tag")


def gitee_latest_release_tag(git_runner: Callable[..., Any] | None = None) -> str:
    """Fallback for networks that cannot reach GitHub: pick the newest mirrored Gitee tag."""
    runner = git_runner or subprocess.run
    try:
        result = runner(
            ["git", "ls-remote", "--tags", GITEE_REPO_URL],
            capture_output=True,
            text=True,
            timeout=API_TIMEOUT_SECONDS,
        )
    except (OSError, subprocess.SubprocessError) as error:
        raise GiteePublishError(f"Gitee tags could not be listed: {error}") from None
    if result.returncode != 0:
        raise GiteePublishError("Gitee tags could not be listed")
    tags = []
    for line in result.stdout.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[1].startswith("refs/tags/"):
            tags.append(parts[1].removeprefix("refs/tags/"))
    return select_latest_release_tag(tags)


def latest_release_tag(opener: Callable[..., Any] | None = None, git_runner: Callable[..., Any] | None = None) -> str:
    """Return the newest app release tag, falling back to the Gitee tag mirror.

    The GitHub releases atom feed lists published releases (including prereleases)
    newest first without a token. Some CI runners cannot reach GitHub, so when that
    feed fails the highest mirrored Gitee tag is used instead.
    """
    try:
        return _github_latest_release_tag(opener)
    except GiteePublishError as github_error:
        try:
            return gitee_latest_release_tag(git_runner)
        except GiteePublishError as gitee_error:
            raise GiteePublishError(f"{github_error}; Gitee fallback failed: {gitee_error}") from None


def release_asset_names(tag: str) -> list[str]:
    match = RELEASE_TAG.fullmatch(tag)
    if not match:
        raise GiteePublishError("Release tag must be vX.Y.Z or vX.Y.Z-test.N")
    base = ".".join(match.groups()[:3])
    return [f"mcarplay-{base}.apk", "SHA256SUMS.txt", "signing-certificate.txt"]


def release_files(artifact_dir: Path, tag: str, token: str) -> list[Path]:
    names = release_asset_names(tag)
    apk = artifact_dir / names[0]
    checksums = artifact_dir / names[1]
    certificate = artifact_dir / names[2]
    files = [apk, checksums, certificate]
    for path in files:
        if path.is_symlink() or not path.is_file() or path.stat().st_size == 0:
            raise GiteePublishError(f"Required release asset is missing or invalid: {path.name}")
        if token.encode() in path.read_bytes():
            raise GiteePublishError("GITEE_TOKEN appears in a release asset; publishing refused")
    if apk.stat().st_size > MAX_APK_BYTES:
        raise GiteePublishError("APK exceeds the 100 MB release limit")
    manifest = checksums.read_text(encoding="utf-8")
    entries = [
        match.group(1).lower()
        for line in manifest.splitlines()
        if (match := re.fullmatch(r"([a-fA-F0-9]{64})\s+\*?(?:\./)?([^/\s]+)\s*", line))
        and match.group(2) == apk.name
    ]
    actual_hash = hashlib.sha256(apk.read_bytes()).hexdigest()
    if len(entries) != 1 or entries[0] != actual_hash:
        raise GiteePublishError("SHA256SUMS.txt does not contain the APK's matching SHA-256")
    if "Signer #1 certificate SHA-256 digest:" not in certificate.read_text(encoding="utf-8", errors="replace"):
        raise GiteePublishError("signing-certificate.txt does not contain the apksigner certificate report")
    return files


class GiteeReleasePublisher:
    def __init__(self, api: GiteeApi, sleeper: Callable[[float], None] = time.sleep):
        self.api = api
        self._sleep = sleeper

    def is_published(self, tag: str) -> bool:
        """True when the Gitee release exists and already carries every release asset."""
        names = release_asset_names(tag)
        tag_path = f"/releases/tags/{urllib.parse.quote(tag, safe='')}"
        release = self._get_release(tag_path)
        if release is None:
            return False
        attachments = self._list_attachments(f"/releases/{release['id']}/attach_files")
        present = {item.get("name") for item in attachments if isinstance(item.get("name"), str)}
        return all(name in present for name in names)

    def publish(self, tag: str, commit: str, notes: str, artifact_dir: Path) -> None:
        token = self.api.token
        if token.encode() in notes.encode():
            raise GiteePublishError("GITEE_TOKEN appears in release notes; publishing refused")
        notes_heading = notes.splitlines()[0].strip() if notes.splitlines() else ""
        if notes_heading != f"# mcarplay {tag}":
            raise GiteePublishError("Release notes heading does not match the requested tag")
        files = release_files(artifact_dir, tag, token)
        match = RELEASE_TAG.fullmatch(tag)
        assert match is not None
        prerelease = "true" if match.group(4) is not None else "false"
        release_fields = {
            "tag_name": tag,
            "name": notes_heading.removeprefix("# ") + (" (test)" if prerelease == "true" else ""),
            "body": notes,
            "prerelease": prerelease,
        }
        tag_path = f"/releases/tags/{urllib.parse.quote(tag, safe='')}"
        release = self._get_release(tag_path)
        if release is None:
            self._wait_for_mirror(commit)
            release = self._create_release(tag_path, {**release_fields, "target_commitish": commit})
        else:
            release_id = release["id"]
            self._retry("update release", lambda: self.api.request("PATCH", f"/releases/{release_id}", release_fields))

        release_id = release["id"]
        attachment_path = f"/releases/{release_id}/attach_files"
        for path in files:
            self._sync_asset(attachment_path, path, tag)

    def _get_release(self, tag_path: str) -> dict[str, Any] | None:
        try:
            response = self._retry("read release", lambda: self.api.request("GET", tag_path))
        except GiteePublishError as error:
            if error.status == 404:
                return None
            raise
        return response if self._valid_release(response) else None

    def _create_release(self, tag_path: str, fields: dict[str, str]) -> dict[str, Any]:
        last_error: GiteePublishError | None = None
        for attempt in range(1, RETRY_ATTEMPTS + 1):
            try:
                response = self.api.request("POST", "/releases", fields)
            except GiteePublishError as error:
                response = None
                last_error = error
            if self._valid_release(response):
                return response

            # Gitee can return HTTP 200 with an empty body while the release is
            # becoming visible. Re-read by tag before another POST so retries stay idempotent.
            existing = self._get_release(tag_path)
            if existing is not None:
                return existing
            if last_error is not None and not self._is_retryable(last_error) and last_error.status not in {409, 422}:
                raise last_error
            if attempt < RETRY_ATTEMPTS:
                print(f"Retrying Gitee release creation, round {attempt + 1}/{RETRY_ATTEMPTS}")
                self._sleep(float(RETRY_BASE_DELAY_SECONDS * attempt))
        status = last_error.status if last_error is not None else None
        raise GiteePublishError(f"Gitee could not create the release after {RETRY_ATTEMPTS} attempts", status)

    def _wait_for_mirror(self, commit: str) -> None:
        commit_path = f"/commits/{urllib.parse.quote(commit, safe='')}"
        for attempt in range(1, MIRROR_WAIT_ATTEMPTS + 1):
            try:
                response = self._retry("check mirrored commit", lambda: self.api.request("GET", commit_path))
            except GiteePublishError as error:
                if error.status != 404:
                    raise
                response = None
            if isinstance(response, dict) and response.get("sha") == commit:
                print(f"Gitee mirror commit is available after wait round {attempt}/{MIRROR_WAIT_ATTEMPTS}")
                return
            print(
                f"Gitee mirror commit not visible; waiting round {attempt}/{MIRROR_WAIT_ATTEMPTS} "
                f"({MIRROR_WAIT_INTERVAL_SECONDS}s interval)"
            )
            if attempt < MIRROR_WAIT_ATTEMPTS:
                self._sleep(float(MIRROR_WAIT_INTERVAL_SECONDS))
        raise GiteePublishError(
            f"Gitee mirror commit was unavailable after {MIRROR_WAIT_ATTEMPTS} rounds "
            f"at {MIRROR_WAIT_INTERVAL_SECONDS}s intervals "
            f"({MIRROR_WAIT_ATTEMPTS * MIRROR_WAIT_INTERVAL_SECONDS}s total)"
        )

    @staticmethod
    def _valid_release(release: Any) -> bool:
        release_id = release.get("id") if isinstance(release, dict) else None
        return isinstance(release_id, int) and not isinstance(release_id, bool) and release_id > 0

    def _sync_asset(self, attachment_path: str, path: Path, tag: str) -> None:
        local_digest = hashlib.sha256(path.read_bytes()).hexdigest()
        local_size = path.stat().st_size
        attachments = self._list_attachments(attachment_path)
        existing = [item for item in attachments if item.get("name") == path.name]
        for item in existing:
            if not isinstance(item.get("id"), int):
                raise GiteePublishError(f"Gitee attachment {path.name} has no valid ID")
        exact = [item for item in existing if self._matches_file(item, local_digest, local_size)]
        if exact:
            keep = exact[0]
            self._remove_duplicates(attachment_path, path.name, existing, keep)
            print(f"Skipped identical {path.name} on Gitee release {tag}")
            return

        self._retry(f"upload {path.name}", lambda: self.api.request("POST", attachment_path, upload=path))
        after_upload, verified = self._retry(
            f"verify uploaded {path.name}",
            lambda: self._find_verified_attachment(attachment_path, path.name, local_digest, local_size),
        )
        self._remove_duplicates(attachment_path, path.name, after_upload, verified[0])
        print(f"Uploaded and verified {path.name} to Gitee release {tag}")

    def _find_verified_attachment(
        self,
        attachment_path: str,
        name: str,
        expected_digest: str,
        expected_size: int,
    ) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
        attachments = [item for item in self._list_attachments(attachment_path) if item.get("name") == name]
        for item in attachments:
            if not isinstance(item.get("id"), int) or isinstance(item.get("id"), bool):
                raise GiteePublishError(f"Gitee attachment {name} has no valid ID after upload")
        verified = [item for item in attachments if self._matches_file(item, expected_digest, expected_size)]
        if not verified:
            raise GiteePublishError(f"Uploaded Gitee attachment {name} is not yet visible or failed SHA-256 verification")
        return attachments, verified

    def _list_attachments(self, attachment_path: str) -> list[dict[str, Any]]:
        def request_list() -> list[dict[str, Any]]:
            attachments = self.api.request("GET", attachment_path + "?page=1&per_page=100")
            if not isinstance(attachments, list) or any(not isinstance(item, dict) for item in attachments):
                raise GiteePublishError("Gitee attachment list response is invalid")
            return attachments

        return self._retry("list release attachments", request_list)

    def _matches_file(self, attachment: dict[str, Any], expected_digest: str, expected_size: int) -> bool:
        url = attachment.get("browser_download_url")
        if not isinstance(url, str) or not url:
            return False
        # A broken/stale same-name attachment must not block uploading a replacement.
        try:
            digest, size = self._retry("verify remote attachment", lambda: self.api.download_sha256(url))
        except GiteePublishError:
            return False
        return size == expected_size and digest == expected_digest

    def _remove_duplicates(
        self,
        attachment_path: str,
        name: str,
        attachments: list[dict[str, Any]],
        keep: dict[str, Any],
    ) -> None:
        keep_id = keep["id"]
        for attachment in attachments:
            if attachment.get("id") == keep_id:
                continue
            attachment_id = attachment.get("id")
            if not isinstance(attachment_id, int):
                raise GiteePublishError(f"Gitee attachment {name} has no valid ID")
            self._retry(
                f"remove stale {name}",
                lambda attachment_id=attachment_id: self.api.request("DELETE", f"{attachment_path}/{attachment_id}"),
            )

    def _retry(self, operation_name: str, operation: Callable[[], Any]) -> Any:
        for attempt in range(1, RETRY_ATTEMPTS + 1):
            try:
                return operation()
            except GiteePublishError as error:
                if not self._is_retryable(error):
                    raise
                if attempt == RETRY_ATTEMPTS:
                    raise GiteePublishError(
                        f"Gitee could not {operation_name} after {RETRY_ATTEMPTS} attempts: {error}",
                        error.status,
                    ) from None
                print(f"Retrying Gitee {operation_name}, round {attempt + 1}/{RETRY_ATTEMPTS}")
                self._sleep(float(RETRY_BASE_DELAY_SECONDS * attempt))
        raise AssertionError("unreachable")

    @staticmethod
    def _is_retryable(error: GiteePublishError) -> bool:
        return error.status is None or error.status in RETRYABLE_HTTP_STATUSES


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--latest-tag", action="store_true", help="print the newest GitHub release tag and exit")
    parser.add_argument("--check-published", action="store_true", help="exit 0 when the tag's Gitee release already has every asset")
    parser.add_argument("--tag")
    parser.add_argument("--commit")
    parser.add_argument("--notes-file", type=Path)
    parser.add_argument("--artifact-dir", type=Path)
    args = parser.parse_args(argv)
    if args.latest_tag:
        try:
            print(latest_release_tag())
        except GiteePublishError as error:
            print(f"Could not resolve the latest GitHub release tag: {error}", file=sys.stderr)
            return 1
        return 0
    if not args.tag:
        parser.error("--tag is required unless --latest-tag is used")
    if args.check_published:
        token = os.environ.get("GITEE_TOKEN", "")
        try:
            published = GiteeReleasePublisher(GiteeApi(token)).is_published(args.tag)
        except GiteePublishError as error:
            print(f"Gitee release check failed: {error}", file=sys.stderr)
            return 2
        if published:
            print(f"Gitee release {args.tag} already has every release asset")
            return 0
        print(f"Gitee release {args.tag} is not complete yet")
        return 1
    if not (args.commit and args.notes_file and args.artifact_dir):
        parser.error("--commit, --notes-file and --artifact-dir are required")
    token = os.environ.get("GITEE_TOKEN", "")
    try:
        notes = args.notes_file.read_text(encoding="utf-8")
        GiteeReleasePublisher(GiteeApi(token)).publish(args.tag, args.commit, notes, args.artifact_dir)
    except (OSError, GiteePublishError) as error:
        print(f"Gitee release publish failed: {error}", file=sys.stderr)
        return 1
    print(f"Published Gitee release {args.tag}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
