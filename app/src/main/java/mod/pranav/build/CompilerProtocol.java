package mod.pranav.build;

final class CompilerProtocol {
    static final int MESSAGE_START = 1;
    static final int MESSAGE_CANCEL = 2;
    static final int MESSAGE_PROGRESS = 3;
    static final int MESSAGE_RESULT = 4;
    static final String KEY_REQUEST = "request";
    static final String KEY_RESULT = "result";
    static final String KEY_REQUEST_ID = "request_id";
    static final String KEY_MESSAGE = "message";

    private CompilerProtocol() {
    }
}