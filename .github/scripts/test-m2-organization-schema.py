"""Host-side SQLite regression for the additive Room 2 -> 3 DDL; not an Android test."""
import json
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCHEMAS = ROOT / "app/schemas/cz.craftplan.app.DocumentDatabase"


def schema(version):
    return json.loads((SCHEMAS / f"{version}.json").read_text())["database"]


def provision(db, version):
    for entity in schema(version)["entities"]:
        name = entity["tableName"]
        db.execute(entity["createSql"].replace("${TABLE_NAME}", name))
        for index in entity.get("indices", []):
            db.execute(index["createSql"].replace("${TABLE_NAME}", name))


def kotlin_statements(filename, pattern):
    path = ROOT / "app/src/main/java/cz/craftplan/app" / filename
    return re.search(pattern, path.read_text(), re.DOTALL).group(1)


class OrganizationSchemaTest(unittest.TestCase):
    def setUp(self):
        self.db = self.addCleanupFor(sqlite3.connect(":memory:"))
        self.db.execute("PRAGMA foreign_keys=ON")
        provision(self.db, 2)
        self.db.execute("INSERT INTO document_head VALUES ('m1', 'generation', 'revision', NULL)")
        self.db.execute("INSERT INTO document_revision VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        ("revision", "m1", "generation", None, "op", 1, "digest", b'\x00exact\xff'))
        self.db.execute("INSERT INTO photo_import VALUES ('m1', X'112233')")
        ddl = kotlin_statements("DocumentDatabase.kt", r"ORGANIZATION_SCHEMA = listOf\((.*?)\n\)")
        self.ddl = [triple or single for triple, single in re.findall(r'"""(.*?)"""|"([^"]*)"', ddl, re.S)]
        self.assertEqual(len(self.ddl), 4)

    def addCleanupFor(self, connection):
        self.addCleanup(connection.close)
        return connection

    def migrate(self):
        with self.db:
            for stmt in self.ddl:
                self.db.execute(stmt)

    def test_existing_rows_unchanged_and_migrated_shape_matches_export(self):
        table_names = [entity["tableName"] for entity in schema(2)["entities"]]
        before = {name: self.db.execute(f"SELECT * FROM {name}").fetchall() for name in table_names}
        self.migrate()
        self.assertEqual(before, {name: self.db.execute(f"SELECT * FROM {name}").fetchall() for name in table_names})
        self.assertEqual(self.db.execute("PRAGMA integrity_check").fetchone(), ("ok",))
        self.assertEqual(self.db.execute("PRAGMA foreign_key_check").fetchall(), [])
        expected = self.addCleanupFor(sqlite3.connect(":memory:"))
        provision(expected, 3)
        for table in table_names + ["organization_node", "photo_placement"]:
            for pragma in ("table_info", "foreign_key_list", "index_list"):
                self.assertEqual(expected.execute(f"PRAGMA {pragma}({table})").fetchall(),
                                 self.db.execute(f"PRAGMA {pragma}({table})").fetchall(), (table, pragma))

    def test_reservations_cannot_target_missing_nodes_or_appear_before_head(self):
        self.migrate()
        self.db.execute("INSERT INTO organization_node VALUES ('owner', NULL, 1, NULL, NULL, NULL, 0)")
        self.db.execute("INSERT INTO organization_node VALUES ('job', 'owner', 2, NULL, NULL, NULL, 0)")
        self.db.execute("INSERT INTO organization_node VALUES ('folder', 'job', 3, NULL, NULL, NULL, 0)")
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO photo_placement VALUES ('orphan', 'missing')")
        self.db.execute("INSERT INTO photo_placement VALUES ('fresh', 'folder')")
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO photo_placement VALUES ('fresh', 'job')")
        query = kotlin_statements("Organization.kt", r'@Query\("""(SELECT p\.\*.*?)"""\)')
        self.assertEqual(self.db.execute(query).fetchall(), [])
        self.db.execute("INSERT INTO document_head VALUES ('fresh', 'generation', NULL, NULL)")
        self.assertEqual(self.db.execute(query).fetchall(), [])
        self.db.execute("UPDATE document_head SET revisionId='fresh-revision' WHERE documentId='fresh'")
        self.assertEqual(self.db.execute(query).fetchall(), [("fresh", "folder")])


if __name__ == "__main__":
    unittest.main()
