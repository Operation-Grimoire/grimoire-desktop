//! Best-effort first paint. Never migrate, create or write the user's library.
use rusqlite::{Connection, OpenFlags};
use std::{path::Path, time::Duration};

#[derive(Debug, PartialEq)]
pub struct LibraryRow {
    pub source_id: String,
    pub novel_url: String,
    pub title: String,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
}

pub fn read(dir: &Path) -> Vec<LibraryRow> {
    let primary = dir.join("library.sqlite");
    let path = if primary.is_file() {
        primary
    } else {
        dir.join("grimoire.db")
    };
    let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
    Connection::open_with_flags(path, flags)
        .and_then(|db| rows(&db))
        .unwrap_or_default()
}

fn rows(db: &Connection) -> rusqlite::Result<Vec<LibraryRow>> {
    db.busy_timeout(Duration::ZERO)?;
    // BookRecord.kt stores title/author overrides separately from the source JSON.
    // Unknown categories fail closed. Only the daemon is allowed to unlock a shelf.
    let mut statement=db.prepare(
        "SELECT CAST(b.source_id AS TEXT), b.novel_url,
                COALESCE(b.override_title,json_extract(b.metadata,'$.title')),
                COALESCE(b.override_author,json_extract(b.metadata,'$.author')),
                COALESCE(json_extract(b.metadata,'$.overrides.customCoverUrl'),json_extract(b.metadata,'$.thumbnailUrl'))
         FROM books b LEFT JOIN categories c ON b.category_id=c.id
         WHERE b.favorite=1 AND (b.category_id IS NULL OR c.is_hidden=0)
           AND (SELECT application_id FROM pragma_application_id)=0x4752494D
           AND (SELECT user_version FROM pragma_user_version) BETWEEN 9 AND 25
           AND (SELECT value FROM settings WHERE name='phase')='active'
         ORDER BY b.rowid LIMIT 12")?;
    statement
        .query_map([], |row| {
            Ok(LibraryRow {
                source_id: row.get(0)?,
                novel_url: row.get(1)?,
                title: row.get(2)?,
                author: row.get(3)?,
                thumbnail_url: row.get(4)?,
            })
        })?
        .collect()
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exposes_only_visible_favorites_in_supported_stores() {
        let db = Connection::open_in_memory().unwrap();
        db.execute_batch(r#"PRAGMA application_id=0x4752494D;
        PRAGMA user_version=25;
        CREATE TABLE settings(name,value);
        INSERT INTO settings VALUES ('phase','active');
        CREATE TABLE categories(id,is_hidden);
        INSERT INTO categories VALUES(1,1);
        CREATE TABLE books(source_id,novel_url,metadata,favorite,category_id,override_title,override_author);
        INSERT INTO books VALUES (1,'visible','{"title":"A"}',1,NULL,'B',NULL),
        (2,'hidden','{}',1,1,NULL,NULL),(3,'missing','{}',1,2,NULL,NULL),(4,'history','{}',0,NULL,NULL,NULL);"#).unwrap();
        let visible = rows(&db).unwrap();
        assert_eq!(visible.len(), 1);
        assert_eq!(visible[0].title, "B");
        db.execute_batch("PRAGMA user_version=26").unwrap();
        assert!(rows(&db).unwrap().is_empty());
    }
    #[test]
    fn missing_store_is_empty() {
        assert!(read(Path::new("absent-store")).is_empty());
    }
}
