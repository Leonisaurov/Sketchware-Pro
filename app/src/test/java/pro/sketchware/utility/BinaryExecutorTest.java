package pro.sketchware.utility;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class BinaryExecutorTest {
    @Test
    public void reportsNonzeroExitEvenWhenTheProcessWritesNoErrorOutput() {
        BinaryExecutor executor = new BinaryExecutor();
        executor.setCommands(new ArrayList<>(Arrays.asList("sh", "-c", "exit 23")));

        String output = executor.execute();

        assertEquals(23, executor.getExitCode());
        assertTrue(output.contains("23"));
    }
}