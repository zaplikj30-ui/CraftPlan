"""Check three emulator-only snapshots against M1's own synthetic witness."""
import hashlib
import json
from pathlib import Path
import sqlite3
import sys

def digest(data):
    return hashlib.sha256(data).hexdigest()

def read(directory, photos, schema):
    path = (directory / "m1-documents.db").resolve(strict=True)
    with sqlite3.connect(path.as_uri() + "?mode=ro", uri=True) as db:
        assert db.execute("pragma integrity_check").fetchall() == [("ok",)]
        assert db.execute("pragma user_version").fetchone() == (schema,)
        heads = db.execute("select * from document_head order by documentId").fetchall()
        catalog = db.execute("select * from photo_import order by photoId").fetchall()
        revisions = db.execute("select * from document_revision order by revisionId").fetchall()
        assert len(heads) == len(catalog) == 2 and len(revisions) == 4
        by_revision = {row[0]: row for row in revisions}
        by_head = {row[0]: row for row in heads}
        assert set(by_head) == {row[0] for row in catalog} == {p["id"] for p in photos}
        for p in photos:
            first, previous = p["revisions"]
            assert by_head[p["id"]] == (p["id"], p["generation"], first["id"], previous["id"])
            for index, rev in enumerate((first, previous)):
                row = by_revision[rev["id"]]
                assert row[1:5] == (p["id"], p["generation"], previous["id"] if index == 0 else None, rev["operation"])
                assert rev["digest"] == row[6] == digest(row[7])
            media = directory / f"photo-{p['id']}-{p['media']}.jpg"
            assert digest(media.read_bytes()) == p["media"]
        if schema == 17:
            assert db.execute("select count(*) from organization_node").fetchone() == (0,)
            assert db.execute("select count(*) from photo_placement").fetchone() == (0,)
        return heads, catalog, revisions

if __name__ == "__main__":
    lab = Path(sys.argv[1])
    photos = json.loads((lab / "witness.json").read_text())["photos"]
    assert len(photos) == 2
    assert read(lab / "seed", photos, 2) == read(lab / "before", photos, 2) == read(lab / "after", photos, 17)
    print("CRAFTPLAN_SIGNED_UPGRADE_1267_VERIFIED")
