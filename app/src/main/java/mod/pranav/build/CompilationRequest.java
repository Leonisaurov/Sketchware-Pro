package mod.pranav.build;

import android.os.Bundle;

import java.util.UUID;

public final class CompilationRequest {
    private static final String KEY_REQUEST_ID = "request_id";
    private static final String KEY_PROJECT_ID = "project_id";
    private static final String KEY_RULES = "rules";
    private static final String KEY_CONFIG_FILES = "config_files";
    private static final String KEY_LIBRARY_FILES = "library_files";
    private static final String KEY_INPUT_FILES = "input_files";
    private static final String KEY_MIN_API = "min_api";
    private static final String KEY_WORKER_COUNT = "worker_count";
    private static final String KEY_OUTPUT_DIRECTORY = "output_directory";
    private static final String KEY_MAPPING_OUTPUT = "mapping_output";
    private static final String KEY_PROGRAM_CLASS_COUNT = "program_class_count";

    private final String requestId;
    private final String projectId;
    private final String[] rules;
    private final String[] configFiles;
    private final String[] libraryFiles;
    private final String[] inputFiles;
    private final int minApi;
    private final int workerCount;
    private final String outputDirectory;
    private final String mappingOutput;
    private final int programClassCount;

    public CompilationRequest(String projectId, String[] rules, String[] configFiles,
            String[] libraryFiles, String[] inputFiles, int minApi, int workerCount,
            String outputDirectory, String mappingOutput) {
        this(UUID.randomUUID().toString(), projectId, rules, configFiles, libraryFiles,
                inputFiles, minApi, workerCount, outputDirectory, mappingOutput);
    }

    private CompilationRequest(String requestId, String projectId, String[] rules,
            String[] configFiles, String[] libraryFiles, String[] inputFiles, int minApi,
            int workerCount, String outputDirectory, String mappingOutput) {
        this(requestId, projectId, rules, configFiles, libraryFiles, inputFiles, minApi,
                workerCount, outputDirectory, mappingOutput, -1);
    }

    private CompilationRequest(String requestId, String projectId, String[] rules,
            String[] configFiles, String[] libraryFiles, String[] inputFiles, int minApi,
            int workerCount, String outputDirectory, String mappingOutput, int programClassCount) {
        this.requestId = requestId;
        this.projectId = projectId;
        this.rules = copy(rules);
        this.configFiles = copy(configFiles);
        this.libraryFiles = copy(libraryFiles);
        this.inputFiles = copy(inputFiles);
        this.minApi = minApi;
        this.workerCount = workerCount;
        this.outputDirectory = outputDirectory;
        this.mappingOutput = mappingOutput;
        this.programClassCount = programClassCount;
    }

    private static String[] copy(String[] values) {
        return values == null ? new String[0] : values.clone();
    }

    public String getRequestId() {
        return requestId;
    }

    public String getProjectId() {
        return projectId;
    }

    public String[] getRules() {
        return rules.clone();
    }

    public String[] getConfigFiles() {
        return configFiles.clone();
    }

    public String[] getLibraryFiles() {
        return libraryFiles.clone();
    }

    public String[] getInputFiles() {
        return inputFiles.clone();
    }

    public int getMinApi() {
        return minApi;
    }

    public int getWorkerCount() {
        return workerCount;
    }

    public CompilationRequest withWorkerCount(int workerCount) {
        return new CompilationRequest(requestId, projectId, rules, configFiles, libraryFiles,
                inputFiles, minApi, workerCount, outputDirectory, mappingOutput,
                programClassCount);
    }

    public String getOutputDirectory() {
        return outputDirectory;
    }

    public String getMappingOutput() {
        return mappingOutput;
    }

    public int getProgramClassCount() {
        return programClassCount;
    }

    public CompilationRequest withProgramClassCount(int programClassCount) {
        return new CompilationRequest(requestId, projectId, rules, configFiles, libraryFiles,
                inputFiles, minApi, workerCount, outputDirectory, mappingOutput,
                Math.max(-1, programClassCount));
    }

    public Bundle toBundle() {
        Bundle bundle = new Bundle();
        bundle.putString(KEY_REQUEST_ID, requestId);
        bundle.putString(KEY_PROJECT_ID, projectId);
        bundle.putStringArray(KEY_RULES, rules);
        bundle.putStringArray(KEY_CONFIG_FILES, configFiles);
        bundle.putStringArray(KEY_LIBRARY_FILES, libraryFiles);
        bundle.putStringArray(KEY_INPUT_FILES, inputFiles);
        bundle.putInt(KEY_MIN_API, minApi);
        bundle.putInt(KEY_WORKER_COUNT, workerCount);
        bundle.putString(KEY_OUTPUT_DIRECTORY, outputDirectory);
        bundle.putString(KEY_MAPPING_OUTPUT, mappingOutput);
        bundle.putInt(KEY_PROGRAM_CLASS_COUNT, programClassCount);
        return bundle;
    }

    public static CompilationRequest fromBundle(Bundle bundle) {
        if (bundle == null) return null;
        String requestId = bundle.getString(KEY_REQUEST_ID);
        String projectId = bundle.getString(KEY_PROJECT_ID);
        String outputDirectory = bundle.getString(KEY_OUTPUT_DIRECTORY);
        String mappingOutput = bundle.getString(KEY_MAPPING_OUTPUT);
        if (requestId == null || projectId == null || outputDirectory == null
                || mappingOutput == null) {
            return null;
        }
        return new CompilationRequest(requestId, projectId,
                bundle.getStringArray(KEY_RULES), bundle.getStringArray(KEY_CONFIG_FILES),
                bundle.getStringArray(KEY_LIBRARY_FILES), bundle.getStringArray(KEY_INPUT_FILES),
                bundle.getInt(KEY_MIN_API), bundle.getInt(KEY_WORKER_COUNT),
                outputDirectory, mappingOutput, bundle.getInt(KEY_PROGRAM_CLASS_COUNT, -1));
    }
}