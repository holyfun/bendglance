package com.amap.linksdk.aidldefine;
import com.amap.linksdk.aidldefine.ILinkSdkCallback;
// Wire ABI verified against the supplied client and highde 17.02.0.2010.
interface ILinkSdkControl {
    String authenticate();
    String execute(String param);
    boolean registerListener(ILinkSdkCallback callback);
    boolean unregisterListener(ILinkSdkCallback callback);
    boolean ping();
}
