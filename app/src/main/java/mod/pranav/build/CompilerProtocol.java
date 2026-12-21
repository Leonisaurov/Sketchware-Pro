package mod.pranav.build;

import android.os.Bundle;
import android.os.Parcel;

final class CompilerProtocol {
    static final int MAX_IPC_MESSAGE_BYTES = 512 * 1024;
    static final int MESSAGE_START = 1;
    static final int MESSAGE_CANCEL = 2;
    static final int MESSAGE_PROGRESS = 3;
    static final int MESSAGE_RESULT = 4;
    static final String KEY_REQUEST = "request";
    static final String KEY_RESULT = "result";
    static final String KEY_REQUEST_ID = "request_id";
    static final String KEY_MESSAGE = "message";
    static final String KEY_WORKER_PID = "worker_pid";
    static final String KEY_WORKER_OWNED = "worker_owned";

    private CompilerProtocol() {
    }

    static boolean isWithinIpcLimit(Bundle bundle) {
        Parcel parcel = Parcel.obtain();
        try {
            bundle.writeToParcel(parcel, 0);
            return parcel.dataSize() <= MAX_IPC_MESSAGE_BYTES;
        } catch (RuntimeException error) {
            return false;
        } finally {
            parcel.recycle();
        }
    }
}