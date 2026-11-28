from __future__ import annotations

import json
from pathlib import Path
import zipfile

import pytest

from scripts import build_browser_extensions


@pytest.mark.parametrize(
    ("browser", "expected_manifest_version", "expected_members"),
    [
        (
            "chrome",
            3,
            {
                "manifest.json",
                "service_worker.js",
                "offscreen.html",
                "offscreen.js",
                "pcm_worklet.js",
                "native_host.py",
                "BUILD-METADATA.json",
            },
        ),
        (
            "edge",
            3,
            {
                "manifest.json",
                "service_worker.js",
                "offscreen.html",
                "offscreen.js",
                "pcm_worklet.js",
                "native_host.py",
                "BUILD-METADATA.json",
            },
        ),
        (
            "firefox",
            2,
            {
                "manifest.json",
                "background.js",
                "content.js",
                "pcm_worklet.js",
                "native_host.py",
                "BUILD-METADATA.json",
            },
        ),
    ],
)
def test_browser_extension_archives_are_complete_and_loadable(
    browser: str,
    expected_manifest_version: int,
    expected_members: set[str],
    tmp_path: Path,
) -> None:
    archive_path = build_browser_extensions.build(browser, tmp_path)

    expected_suffix = "xpi" if browser == "firefox" else "zip"
    assert archive_path.name == f"echocrypt-{browser}.{expected_suffix}"
    assert zipfile.is_zipfile(archive_path)
    with zipfile.ZipFile(archive_path) as archive:
        assert archive.testzip() is None
        assert set(archive.namelist()) == expected_members
        manifest = json.loads(archive.read("manifest.json"))
        metadata = json.loads(archive.read("BUILD-METADATA.json"))

    assert manifest["manifest_version"] == expected_manifest_version
    assert metadata == {"browser": browser}
    assert "nativeMessaging" in manifest["permissions"]


def test_browser_extension_builder_rejects_unknown_browser(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        build_browser_extensions.build("safari", tmp_path)
