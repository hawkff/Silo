// IAppInstallCallback.aidl
package xyz.serenitty.silo.services;

// One-way: the requester may be frozen in the background by now, and Android kills a frozen process that
// receives a synchronous call.
oneway interface IAppInstallCallback {
    void callback(int result);
}
