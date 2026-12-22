package pro.sketchware.hotspotdiagnostic;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public final class DiagnosticActivity extends Activity {
    interface ResultListener {
        void onResult(HotSpotRunResult result);
    }

    interface ProgressListener {
        void onProgress(String message);
    }

    private HotSpotDiagnosticRunner runner;
    private TextView status;
    private EditText heapMiB;
    private boolean running;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        runner = new HotSpotDiagnosticRunner(this);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(24, 24, 24, 24);

        TextView title = new TextView(this);
        title.setText("HotSpot / R8 diagnostic (offline)");
        title.setTextSize(20);
        content.addView(title);

        TextView heapLabel = new TextView(this);
        heapLabel.setText("HotSpot maximum heap (MiB)");
        content.addView(heapLabel);

        heapMiB = new EditText(this);
        heapMiB.setInputType(InputType.TYPE_CLASS_NUMBER);
        heapMiB.setText("1024");
        content.addView(heapMiB);

        Button smoke = new Button(this);
        smoke.setText("Run R8 smoke test (1,000 classes)");
        smoke.setOnClickListener(view -> runFromInput(1000));
        content.addView(smoke);

        Button stress512 = new Button(this);
        stress512.setText("Run 400,000 classes at 512 MiB");
        stress512.setOnClickListener(view -> runDiagnostic(512, 400000, null));
        content.addView(stress512);

        Button stress1g = new Button(this);
        stress1g.setText("Run 400,000 classes at 1 GiB");
        stress1g.setOnClickListener(view -> runDiagnostic(1024, 400000, null));
        content.addView(stress1g);

        Button cancel = new Button(this);
        cancel.setText("Cancel child process");
        cancel.setOnClickListener(view -> {
            if (runner != null) runner.cancel();
        });
        content.addView(cancel);

        status = new TextView(this);
        status.setText("Ready. Runtime and R8 are bundled; no network is used at runtime.");
        content.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
    }

    void runDiagnosticForTest(int heapMiB, int classCount, ResultListener listener) {
        runDiagnostic(heapMiB, classCount, listener);
    }

    void runDiagnosticForTest(int heapMiB, int classCount, ProgressListener progressListener,
            ResultListener resultListener) {
        runDiagnostic(heapMiB, classCount, progressListener, resultListener);
    }

    void cancelDiagnosticForTest() {
        if (runner != null) runner.cancel();
    }

    private void runFromInput(int classCount) {
        try {
            int heap = Integer.parseInt(heapMiB.getText().toString().trim());
            if (heap < 256 || heap > 4096) throw new NumberFormatException();
            runDiagnostic(heap, classCount, null);
        } catch (NumberFormatException error) {
            status.setText("Enter a heap value between 256 and 4096 MiB.");
        }
    }

    private void runDiagnostic(int heap, int classCount, ResultListener resultListener) {
        runDiagnostic(heap, classCount, null, resultListener);
    }

    private void runDiagnostic(int heap, int classCount, ProgressListener progressListener,
            ResultListener resultListener) {
        if (running) {
            status.setText("A compiler process is already running.");
            return;
        }
        running = true;
        status.setText("Preparing OpenJDK runtime and R8 inputs...");
        runner.run(heap, classCount, new HotSpotDiagnosticRunner.Listener() {
            @Override
            public void onProgress(String message) {
                if (progressListener != null) progressListener.onProgress(message);
                runOnUiThread(() -> status.setText(message));
            }

            @Override
            public void onCompleted(HotSpotRunResult result) {
                runOnUiThread(() -> {
                    running = false;
                    status.setGravity(Gravity.START);
                    status.setText(result.summary() + "\n" + result.output);
                });
                if (resultListener != null) resultListener.onResult(result);
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (runner != null) runner.close();
        super.onDestroy();
    }
}