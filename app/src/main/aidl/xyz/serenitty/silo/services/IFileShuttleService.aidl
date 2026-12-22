// IFileShuttleService.aidl
package xyz.serenitty.silo.services;

import android.graphics.Point;
import android.os.ParcelFileDescriptor;

interface IFileShuttleService {
    void ping();
    // The folder's next files by name after [after], or null if there are none: a large folder does not fit one
    // Binder transaction.
    List loadFiles(String path, @nullable String after);
    Map loadFileMeta(String path);
    ParcelFileDescriptor openFile(String path, String mode);
    ParcelFileDescriptor openThumbnail(String path, in Point sizeHint);
    String createFile(String path, String mimeType, String displayName);
    String deleteFile(String path);
    // The renamed file's ID and its folder's, or null if it can't be renamed or the name is taken.
    String[] renameFile(String path, String displayName);
    boolean isChildOf(String parentPath, String childPath);
}
