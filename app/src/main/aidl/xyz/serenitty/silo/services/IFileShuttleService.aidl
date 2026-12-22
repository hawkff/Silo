// IFileShuttleService.aidl
package xyz.serenitty.silo.services;

import android.graphics.Point;
import android.os.ParcelFileDescriptor;

interface IFileShuttleService {
    void ping();
    // One page of a folder from [offset], or null past its end: a large folder does not fit one Binder transaction.
    List loadFiles(String path, int offset);
    Map loadFileMeta(String path);
    ParcelFileDescriptor openFile(String path, String mode);
    ParcelFileDescriptor openThumbnail(String path, in Point sizeHint);
    String createFile(String path, String mimeType, String displayName);
    String deleteFile(String path);
    boolean isChildOf(String parentPath, String childPath);
}
