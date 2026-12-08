// ILoadIconCallback.aidl
package xyz.serenitty.silo.services;

import android.graphics.Bitmap;

// One-way: the requester may be frozen in the background by now, and Android kills a frozen process that
// receives a synchronous call.
oneway interface ILoadIconCallback {
    void callback(in Bitmap icon);
}
