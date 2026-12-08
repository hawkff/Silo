// IGetAppsCallback.aidl
package xyz.serenitty.silo.services;

import xyz.serenitty.silo.util.ApplicationInfoWrapper;

oneway interface IGetAppsCallback {
    // Null lists mean that no snapshot is available.
    void callback(in @nullable List<ApplicationInfoWrapper> apps,
            in @nullable List<String> widgets, in @nullable List<String> packages);
}
