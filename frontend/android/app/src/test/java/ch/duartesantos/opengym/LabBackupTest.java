package ch.duartesantos.opengym;

import org.junit.Test;
import static org.junit.Assert.*;

public class LabBackupTest {
    @Test public void sharedFolderOnlyMatchesThisAppsDatedCopies() {
        boolean lab = BuildConfig.FLAVOR.equals("offline") &&
                (BuildConfig.BUILD_TYPE.equals("debug") || BuildConfig.BUILD_TYPE.equals("lab"));
        assertEquals(lab, BuildConfig.APPLICATION_ID.equals("ch.duartesantos.opengym.offline.lab"));
        String name = "opengym-backup-2026-01-02.json";
        assertEquals(lab ? "lab-" : "", BackupFolderPlugin.PREFIX);
        assertEquals(!lab, BackupFolderPlugin.STORED_NAME.matcher(name).matches());
        assertEquals(lab, BackupFolderPlugin.STORED_NAME.matcher("lab-" + name).matches());
        assertFalse(BackupFolderPlugin.STORED_NAME.matcher("notes.json").matches());
        assertFalse(BackupFolderPlugin.BACKUP_NAME.matcher("lab-" + name).matches());
    }
}
