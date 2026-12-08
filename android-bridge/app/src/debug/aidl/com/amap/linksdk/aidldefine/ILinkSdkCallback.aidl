package com.amap.linksdk.aidldefine;
import android.os.ParcelFileDescriptor;
interface ILinkSdkCallback {
    void onAmapCallback(String data);
    void onAmapCallbackWithFd(String metadata, in ParcelFileDescriptor fd);
}
