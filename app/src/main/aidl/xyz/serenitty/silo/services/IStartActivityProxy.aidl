package xyz.serenitty.silo.services;

import android.content.Intent;

interface IStartActivityProxy {
    void startActivity(in Intent intent);
    // The service calls this from its own process so the client can check the service's UID. One-way, since the
    // client may be frozen in the background, and Android kills a frozen process that receives a synchronous call.
    oneway void confirmEndpoint();
}
