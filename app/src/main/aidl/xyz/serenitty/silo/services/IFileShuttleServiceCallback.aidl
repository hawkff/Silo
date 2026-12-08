// IFileShuttleServiceCallback.aidl
package xyz.serenitty.silo.services;

import xyz.serenitty.silo.services.IFileShuttleService;

// One-way: the requester may be frozen in the background by now, and Android kills a frozen process that
// receives a synchronous call.
oneway interface IFileShuttleServiceCallback {
    void callback(in IFileShuttleService service);
}
