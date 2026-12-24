import hashlib
from pathlib import Path
import tempfile
import unittest

from verify_release import verify


class PromotionTest(unittest.TestCase):
    def test_revision_archive_and_container_must_all_match(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            evidence = root / "evidence"
            evidence.mkdir()
            revision = "a" * 40
            image = "sha256:" + "b" * 64
            (evidence / "revision.txt").write_text(revision)
            (evidence / "image-id.txt").write_text(image)
            (root / "image.tar").write_bytes(b"fixture")
            (evidence / "SHA256SUMS").write_text(hashlib.sha256(b"fixture").hexdigest() + "  image.tar")
            verify(root, revision, image)
            with self.assertRaises(ValueError):
                verify(root, "c" * 40, image)
            with self.assertRaises(ValueError):
                verify(root, revision, "other")
            (root / "image.tar").write_bytes(b"changed")
            with self.assertRaises(ValueError):
                verify(root, revision, image)
