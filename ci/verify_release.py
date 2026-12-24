"""Compare a running Docker container with evidence from a trusted verification job."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess


def verify(folder, revision, identity):
    evidence = folder / "evidence"
    if not re.fullmatch("[0-9a-f]{40}", revision):
        raise ValueError("Expected a full Git revision")
    if (evidence / "revision.txt").read_text().strip() != revision:
        raise ValueError("Unexpected build revision")
    with (folder / "image.tar").open("rb") as archive:
        checksum = hashlib.file_digest(archive, "sha256").hexdigest()
    if (evidence / "SHA256SUMS").read_text().split() != [checksum, "image.tar"]:
        raise ValueError("Image archive does not match verification evidence")
    if identity != (evidence / "image-id.txt").read_text().strip():
        raise ValueError("Running image differs from tested image")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("revision")
    parser.add_argument("container")
    args = parser.parse_args()
    result = subprocess.check_output(["docker", "container", "inspect", "--format",
                                      "[{{json .Image}},{{json .State.Running}}]", "--", args.container], text=True)
    image_id, running = json.loads(result)
    if not running:
        raise ValueError("Candidate container is stopped")
    verify(args.folder, args.revision, image_id)
    print("Container image matches the supplied release evidence")
