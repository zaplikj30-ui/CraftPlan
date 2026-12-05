package cz.craftplan.qa;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Base64;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Path;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Instrumentation APK only. No user data, writable documents, or network. */
public final class SlowBackupDocumentsProvider extends DocumentsProvider {
    private static final String ROOT_ID = "slow-source";
    private static final String DIRECTORY = "only-directory";
    private static final String DOCUMENT = "only-test-archive";
    private static final String ROOT_NAME = "CraftPlan QA pomaly zdroj";
    private static final String FILE_NAME = "CraftPlan-QA-slow-fixture.zip";
    private static final String ZIP = "application/zip";
    // A STORED v1 archive containing just one synthetic, namelike test node,
    // UUID 1e45df8e-8ab3-41e7-aaaf-a95d647b9900, with manifest SHA-256 and no media.
    private static final byte[] PICKER_FIXTURE = Base64.decode(
            "UEsDBBQAAAAAAAAAIQDAFl7YsgAAALIAAAAUAAAAY3JhZnRwbGFuLWJhY2t1cC5iaW5DUEJLAAAAAQAAAAEAJGVjN2ViYjM0LTQzNGMtNGEyZC1iMWFiLWQ0MWVjNTI1YzkwMAAkN2M5YTQ4YzgtNmQzZS00ZDAyLTkwZjQtMDBhMDFhN2NiYzg3AQAAAAEAJDFlNDVkZjhlLThhYjMtNDFlNy1hYWFmLWE5NWQ2NDdiOTkwMAAAAAABAQAZUUEgQW5kcm9pZCBQaWNrZXIgRml4dHVyZQAAAAAAAAAAAAEAAAAAUEsDBBQAAAAAAAAAIQBUF01OQAAAAEAAAAAXAAAAY3JhZnRwbGFuLWJhY2t1cC5zaGEyNTZkYjczNmZiZjMxNGNlYzcxMjljMjc1YTQ5YTY0Y2Y2YjA0NTc2OGI0OTczNWNkMTgwZGJkZGE5NzJkNzEzY2M1UEsBAhQDFAAAAAAAAAAhAMAWXtiyAAAAsgAAABQAAAAAAAAAAAAAAIABAAAAAGNyYWZ0cGxhbi1iYWNrdXAuYmluUEsBAhQDFAAAAAAAAAAhAFQXTU5AAAAAQAAAABcAAAAAAAAAAAAAAIAB5AAAAGNyYWZ0cGxhbi1iYWNrdXAuc2hhMjU2UEsFBgAAAAACAAIAhwAAAFkBAAAAAA==",
            Base64.DEFAULT);
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicInteger paused = new AtomicInteger();
    private final AtomicInteger released = new AtomicInteger();

    @Override public boolean onCreate() { return true; }

    private boolean available() {
        return "SM-X936B".equals(Build.MODEL) && getContext() != null
                && ("cz.craftplan.app.m2standardqa.test".equals(getContext().getPackageName()) || integrated());
    }

    private boolean integrated() {
        return getContext() != null && "cz.craftplan.app.m2startupqa.test".equals(getContext().getPackageName());
    }

    private String rootName() { return integrated() ? "CraftPlan QA ZIP source" : ROOT_NAME; }
    private String fileName() { return integrated() ? "CraftPlan-QA-picker-fixture.zip" : FILE_NAME; }

    private void require(boolean valid) throws FileNotFoundException {
        if (!available() || !valid) throw new FileNotFoundException();
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection != null ? projection : new String[] {
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES
        });
        if (available()) {
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : cursor.getColumnNames()) row.add(switch (column) {
                case Root.COLUMN_ROOT_ID -> ROOT_ID;
                case Root.COLUMN_DOCUMENT_ID -> DIRECTORY;
                case Root.COLUMN_TITLE -> rootName();
                case Root.COLUMN_FLAGS -> Root.FLAG_LOCAL_ONLY;
                case Root.COLUMN_MIME_TYPES -> ZIP;
                default -> null;
            });
        }
        return cursor;
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        require(DIRECTORY.equals(id) || DOCUMENT.equals(id));
        return document(id, projection);
    }

    @Override public Cursor queryChildDocuments(String id, String[] projection, String sortOrder)
            throws FileNotFoundException {
        require(DIRECTORY.equals(id));
        return document(DOCUMENT, projection);
    }

    private Cursor document(String id, String[] projection) {
        boolean isDirectory = DIRECTORY.equals(id);
        MatrixCursor cursor = new MatrixCursor(projection != null ? projection : new String[] {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
        });
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cursor.getColumnNames()) row.add(switch (column) {
            case Document.COLUMN_DOCUMENT_ID -> id;
            case Document.COLUMN_DISPLAY_NAME -> isDirectory ? rootName() : fileName();
            case Document.COLUMN_MIME_TYPE -> isDirectory ? Document.MIME_TYPE_DIR : ZIP;
            case Document.COLUMN_FLAGS -> 0;
            case Document.COLUMN_LAST_MODIFIED -> 1L;
            case Document.COLUMN_SIZE -> integrated() && !isDirectory ? (long) PICKER_FIXTURE.length : null;
            case "craftplan_opened" -> opened.get();
            case "craftplan_paused" -> paused.get();
            case "craftplan_released" -> released.get();
            default -> null; // Unknown length; use the streaming Android path.
        });
        return cursor;
    }

    @Override public Path findDocumentPath(String parent, String id) throws FileNotFoundException {
        require((parent == null || DIRECTORY.equals(parent)) && (DIRECTORY.equals(id) || DOCUMENT.equals(id)));
        return new Path(parent == null ? ROOT_ID : null,
                DIRECTORY.equals(id) ? List.of(DIRECTORY) : List.of(DIRECTORY, DOCUMENT));
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal ignored)
            throws FileNotFoundException {
        require(DOCUMENT.equals(id) && "r".equals(mode));
        final ParcelFileDescriptor[] ends;
        try {
            ends = ParcelFileDescriptor.createReliablePipe();
        } catch (IOException cause) {
            FileNotFoundException error = new FileNotFoundException("Cannot create isolated test stream");
            error.initCause(cause);
            throw error;
        }
        paused.incrementAndGet();
        opened.incrementAndGet();
        new Thread(() -> {
            try (ParcelFileDescriptor.AutoCloseOutputStream stream =
                         new ParcelFileDescriptor.AutoCloseOutputStream(ends[1])) {
                if (integrated()) {
                    stream.write(PICKER_FIXTURE);
                } else {
                    SystemClock.sleep(9_000);
                    stream.write(new byte[] { 1, 2, 3, 4 }); // Deliberately not a valid archive.
                }
            } catch (IOException canceledRead) {
                // The consumer closed after canceling, which is also valid.
            } finally {
                released.incrementAndGet();
                paused.decrementAndGet();
            }
        }, "CraftPlan-QA-slow-source").start();
        return ends[0];
    }
}
