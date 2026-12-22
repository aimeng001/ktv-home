"""Contract tests for the T09 GitHub Release workflow.

These tests intentionally inspect the workflow as configuration.  They do not
contact GitHub or publish artifacts; they protect the release safety gates that
can be checked locally.
"""

from pathlib import Path
import re
import unittest


WORKFLOW = Path(__file__).parents[1] / ".github" / "workflows" / "release.yml"
DOCKERFILE = Path(__file__).parents[1] / "backend" / "Dockerfile"
SAFE_VERSION = re.compile(
    r"^[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?$"
)


def job_block(workflow: str, name: str) -> str:
    match = re.search(
        rf"(?ms)^  {re.escape(name)}:\n(.*?)(?=^  [A-Za-z0-9_-]+:\n|\Z)",
        workflow,
    )
    if match is None:
        raise AssertionError(f"workflow job {name!r} is missing")
    return match.group(0)


class ReleaseWorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.workflow = WORKFLOW.read_text(encoding="utf-8")

    def test_release_source_gate_protects_every_publish_path(self) -> None:
        source_gate = job_block(self.workflow, "release-source")
        release_meta = job_block(self.workflow, "release-meta")
        image = job_block(self.workflow, "image")
        github_release = job_block(self.workflow, "github-release")

        self.assertIn("GITHUB_EVENT_NAME", source_gate)
        self.assertIn("GITHUB_REF_NAME", source_gate)
        self.assertIn("git merge-base --is-ancestor", source_gate)
        self.assertIn("needs: release-source", release_meta)
        self.assertIn("android-tv", image)
        self.assertNotIn("windows-player", self.workflow)
        self.assertIn("image", github_release)

    def test_release_publishes_a_manifest_bound_to_the_image_digest(self) -> None:
        image = job_block(self.workflow, "image")
        github_release = job_block(self.workflow, "github-release")

        self.assertIn("outputs:", image)
        self.assertIn("steps.publish_image.outputs.digest", image)
        self.assertIn("release_manifest.py", github_release)
        self.assertIn("needs.image.outputs.image_digest", github_release)
        self.assertIn("release-assets/release-manifest.json", github_release)

    def test_release_source_gate_rejects_non_master_dispatches(self) -> None:
        source_gate = job_block(self.workflow, "release-source")

        self.assertRegex(source_gate, r'GITHUB_EVENT_NAME.*workflow_dispatch')
        self.assertRegex(source_gate, r'GITHUB_REF_NAME.*master')
        self.assertRegex(source_gate, r'GITHUB_REF_TYPE.*tag')

    def test_release_metadata_has_a_safe_version_contract(self) -> None:
        release_meta = job_block(self.workflow, "release-meta")

        self.assertRegex(release_meta, r'\[\[\s*"\$version"\s*=~')
        self.assertIn("Invalid release version", release_meta)
        self.assertIsNotNone(SAFE_VERSION.fullmatch("1.0.0"))
        self.assertIsNotNone(SAFE_VERSION.fullmatch("1.0.0-unstable.3"))
        self.assertIsNone(SAFE_VERSION.fullmatch("1.0.0/rc1"))
        self.assertIsNone(SAFE_VERSION.fullmatch("1.0.0:rc1"))

    def test_docker_image_wires_source_revision_and_build_time(self) -> None:
        dockerfile = DOCKERFILE.read_text(encoding="utf-8")
        image = job_block(self.workflow, "image")

        self.assertIn("org.opencontainers.image.revision", dockerfile)
        self.assertIn("org.opencontainers.image.created", dockerfile)
        self.assertIn("KTV_GIT_SHA", dockerfile)
        self.assertIn("KTV_BUILD_TIME", dockerfile)
        self.assertIn("KTV_GIT_SHA=${{ github.sha }}", image)
        self.assertIn("KTV_BUILD_TIME=", image)

    def test_runtime_image_drops_privileges_before_starting_java(self) -> None:
        dockerfile = DOCKERFILE.read_text(encoding="utf-8")

        self.assertIn("addgroup", dockerfile)
        self.assertIn("adduser", dockerfile)
        self.assertIn("su-exec", dockerfile)
        self.assertIn("ktv:ktv", dockerfile)
        self.assertIn("home-ktv-entrypoint", dockerfile)

    def test_runtime_gate_checks_pid1_uid_instead_of_docker_exec_user(self) -> None:
        runtime = job_block(self.workflow, "docker-runtime-test")

        self.assertIn("/proc/1/status", runtime)
        self.assertIn("Uid:", runtime)
        self.assertNotIn("docker exec home-ktv-ci-app id -u", runtime)

    def test_production_compose_files_do_not_have_a_default_database_password(self) -> None:
        for filename in ("docker-compose.yml", "docker-compose.prebuilt.yml"):
            compose = (WORKFLOW.parents[2] / filename).read_text(encoding="utf-8")
            self.assertIn("KTV_DB_PASSWORD:?", compose, filename)
            self.assertNotIn("KTV_DB_PASSWORD:-ktv", compose, filename)

        application = (WORKFLOW.parents[2] / "backend" / "src" / "main" / "resources" / "application.yml").read_text(
            encoding="utf-8"
        )
        self.assertIn("SPRING_DATASOURCE_PASSWORD:}", application)
        self.assertNotIn("SPRING_DATASOURCE_PASSWORD:ktv", application)

    def test_release_image_waits_for_all_quality_gates(self) -> None:
        image = job_block(self.workflow, "image")
        runtime = job_block(self.workflow, "docker-runtime-test")
        large_scan = job_block(self.workflow, "large-scan-gate")
        backend = job_block(self.workflow, "backend-release-gate")

        for gate in ("backend-release-gate", "large-scan-gate", "docker-runtime-test"):
            self.assertIn(gate, image)
        self.assertIn("./mvnw --batch-mode", backend)
        self.assertIn("test", backend)
        self.assertIn("runLargeLibraryScanTest=true", large_scan)
        self.assertIn("scanRows=10000", large_scan)
        self.assertNotIn("scanRows=100000", large_scan)
        self.assertIn("-Xmx512m", large_scan)
        self.assertIn("docker build", runtime)
        self.assertIn("/api/build-info", runtime)
        self.assertIn("/api/admin/scan/start", runtime)
        self.assertIn("/api/admin/diagnostics/memory", runtime)

    def test_large_scan_gate_allows_measured_bootstrap_time(self) -> None:
        large_scan = job_block(self.workflow, "large-scan-gate")
        self.assertIn("-DscanBootstrapTimeoutSeconds=600", large_scan)

    def test_android_release_gate_pins_the_signer_certificate(self) -> None:
        android_tv = job_block(self.workflow, "android-tv")

        self.assertIn("KTV_TV_CERT_SHA256", android_tv)
        self.assertIn("apksigner verify --print-certs", android_tv)
        self.assertIn("certificate SHA-256 digest", android_tv)
        self.assertIn("Signer certificate mismatch", android_tv)
        self.assertIn("ANDROID_HOME/build-tools/35.0.0", android_tv)
        self.assertIn("GITHUB_PATH", android_tv)

    def test_ci_runtime_compose_is_bounded_and_external_source_is_read_only(self) -> None:
        compose = (WORKFLOW.parents[2] / "docker-compose.ci.yml").read_text(encoding="utf-8")

        self.assertIn("mem_limit: 768m", compose)
        self.assertIn("-Xms128m -Xmx512m", compose)
        self.assertIn("KTV_LIBRARY_MODE: EXTERNAL_READ_ONLY", compose)
        self.assertIn("target: /source-music", compose)
        self.assertIn("read_only: true", compose)

    def test_docker_image_defaults_data_path_to_mounted_data_volume(self) -> None:
        dockerfile = DOCKERFILE.read_text(encoding="utf-8")

        self.assertIn("KTV_DATA_PATH=/data", dockerfile)

    def test_docker_image_keeps_stable_layers_before_release_metadata(self) -> None:
        dockerfile = DOCKERFILE.read_text(encoding="utf-8")

        apk_pos = dockerfile.index("apk add --no-cache ffmpeg")
        vision_pos = dockerfile.index("backend/src/main/resources/vision/ /app/vision/")
        entrypoint_pos = dockerfile.index("backend/docker-entrypoint.sh /usr/local/bin/home-ktv-entrypoint")
        lib_pos = dockerfile.index("/build/extracted/lib /app/extracted/lib")
        app_pos = dockerfile.index("/build/extracted/home-ktv-server.jar /app/extracted/app.jar")
        version_pos = dockerfile.index("ARG KTV_RELEASE_VERSION=")
        sha_pos = dockerfile.index("ARG KTV_GIT_SHA=")
        build_time_pos = dockerfile.index("ARG KTV_BUILD_TIME=")

        self.assertLess(apk_pos, vision_pos)
        self.assertLess(vision_pos, lib_pos)
        self.assertLess(entrypoint_pos, lib_pos)
        self.assertLess(lib_pos, app_pos)
        self.assertLess(app_pos, version_pos)
        self.assertLess(app_pos, sha_pos)
        self.assertLess(app_pos, build_time_pos)
        self.assertNotIn("rm -f /app/app.jar", dockerfile)


if __name__ == "__main__":
    unittest.main()
