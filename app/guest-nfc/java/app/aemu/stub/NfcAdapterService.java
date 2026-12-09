package app.aemu.stub;

import android.app.PendingIntent;
import android.content.IntentFilter;
import android.nfc.BeamShareData;
import android.nfc.INfcAdapter;
import android.nfc.INfcTag;
import android.nfc.IAppCallback;
import android.nfc.Tag;
import android.nfc.TechListParcel;
import android.os.Bundle;
import android.os.IBinder;

/**
 * "nfc": what NfcAdapter.getDefaultAdapter() talks to. The state machine, tag dispatch and Beam live in {@link NfcCore}.
 * Each Android release has its own INfcAdapter (methods were added over time, never reordered); this class implements the
 * union of 4.4 - 13 without @Override, and build.sh compiles it against one release's interface per jar. The card-emulation,
 * NFC-F, DTA and extras interfaces are answered with null: the guest sees an adapter that reads and writes tags and pushes
 * NDEF, and has no host card emulation.
 */
final class NfcAdapterService extends INfcAdapter.Stub {
    private final NfcCore core;

    NfcAdapterService(NfcCore core) { this.core = core; }

    public INfcTag getNfcTagInterface() { return core.tagService; }
    public android.nfc.INfcCardEmulation getNfcCardEmulationInterface() { return null; }
    public android.nfc.INfcFCardEmulation getNfcFCardEmulationInterface() { return null; }
    public android.nfc.INfcAdapterExtras getNfcAdapterExtrasInterface(String pkg) { return null; }
    public android.nfc.INfcDta getNfcDtaInterface(String pkg) { return null; }

    public int getState() { return core.state; }
    public boolean disable(boolean saveState) { return core.setState(false); }
    public boolean enable() { return core.setState(true); }
    public boolean enableNdefPush() { core.ndefPush = true; return true; }
    public boolean disableNdefPush() { core.ndefPush = false; return true; }
    public boolean isNdefPushEnabled() { return core.ndefPush; }
    public void pausePolling(int timeoutInMs) { }
    public void resumePolling() { }

    public void setForegroundDispatch(PendingIntent intent, IntentFilter[] filters, TechListParcel techLists) {
        core.setForeground(intent, filters, techLists != null ? techLists.getTechLists() : null);
    }

    public void setAppCallback(IAppCallback callback) { core.setAppCallback(callback); }
    public void invokeBeam() { core.invokeBeam(); }
    public void invokeBeamInternal(BeamShareData shareData) { core.invokeBeam(); }
    public boolean ignore(int nativeHandle, int debounceMs, android.nfc.ITagRemovedCallback callback) { return false; }
    public void dispatch(Tag tag) { }

    public void setReaderMode(IBinder b, IAppCallback callback, int flags, Bundle extras) { core.setReaderMode(b, callback, flags); }
    public void setP2pModes(int initiatorModes, int targetModes) { }

    public void addNfcUnlockHandler(android.nfc.INfcUnlockHandler unlockHandler, int[] techList) { }
    public void removeNfcUnlockHandler(android.nfc.INfcUnlockHandler unlockHandler) { }
    public void verifyNfcPermission() { }

    // Android 10+: secure NFC; 12+: controller always on
    public boolean isNfcSecureEnabled() { return false; }
    public boolean deviceSupportsNfcSecure() { return false; }
    public boolean setNfcSecure(boolean enable) { return false; }
    public boolean setControllerAlwaysOn(boolean value) { return false; }
    public boolean isControllerAlwaysOn() { return false; }
    public boolean isControllerAlwaysOnSupported() { return false; }
    public void registerControllerAlwaysOnListener(android.nfc.INfcControllerAlwaysOnListener listener) { }
    public void unregisterControllerAlwaysOnListener(android.nfc.INfcControllerAlwaysOnListener listener) { }
}
