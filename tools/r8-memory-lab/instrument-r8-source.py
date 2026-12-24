#!/usr/bin/env python3
import hashlib
import sys
from pathlib import Path


EXPECTED_R8_SHA256 = "3b3b60d97c55b6932c8ce65638173d8d133141cb3bb06069f1185ad65e9aa422"


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit("Usage: instrument-r8-source.py <pinned-R8.java> <new-R8.java>")

    source_path = Path(sys.argv[1])
    output_path = Path(sys.argv[2])
    if source_path.resolve() == output_path.resolve():
        raise SystemExit("Refusing to instrument the source checkout in place")

    source_bytes = source_path.read_bytes()
    source_sha256 = hashlib.sha256(source_bytes).hexdigest()
    if source_sha256 != EXPECTED_R8_SHA256:
        raise SystemExit(f"Unexpected pinned R8.java SHA-256: {source_sha256}")
    text = source_bytes.decode("utf-8")

    replacements = [
        (
            '      // Upfront desugaring generation: Generates new program classes to be added in the app.\n'
            '      CfClassSynthesizerDesugaringEventConsumer classSynthesizerEventConsumer =',
            '      R8PhaseProfiler.begin("class-synthesis-desugaring");\n'
            '      // Upfront desugaring generation: Generates new program classes to be added in the app.\n'
            '      CfClassSynthesizerDesugaringEventConsumer classSynthesizerEventConsumer =',
            "class synthesis and desugaring begin",
        ),
        (
            '      if (appView.getSyntheticItems().hasPendingSyntheticClasses()) {\n'
            '        appView.rebuildAppInfo(timing);\n'
            '      }\n'
            '      timing.end();',
            '      if (appView.getSyntheticItems().hasPendingSyntheticClasses()) {\n'
            '        appView.rebuildAppInfo(timing);\n'
            '      }\n'
            '      R8PhaseProfiler.end("class-synthesis-desugaring", appView.appInfo().classes().size());\n'
            '      timing.end();',
            "class synthesis and desugaring end",
        ),
        (
            '      AppView<AppInfoWithClassHierarchy> appView;\n'
            '      {\n'
            '        timing.begin("Read app");',
            '      AppView<AppInfoWithClassHierarchy> appView;\n'
            '      {\n'
            '        R8PhaseProfiler.begin("application-read");\n'
            '        timing.begin("Read app");',
            "application-read begin",
        ),
        (
            '        timing.end();\n'
            '        options\n'
            '            .getLibraryDesugaringOptions()\n'
            '            .loadMachineDesugaredLibrarySpecification(timing, application);',
            '        timing.end();\n'
            '        R8PhaseProfiler.end("application-read", application.classes().size());\n'
            '        options\n'
            '            .getLibraryDesugaringOptions()\n'
            '            .loadMachineDesugaredLibrarySpecification(timing, application);',
            "application-read end",
        ),
        (
            '      timing.begin("Strip unused code");\n\n'
            '      boolean enableListIterationRewriter;',
            '      timing.begin("Strip unused code");\n'
            '      R8PhaseProfiler.begin("initial-tree-shaking");\n\n'
            '      boolean enableListIterationRewriter;',
            "initial tree-shaking begin",
        ),
        (
            '        timing.begin("Before enqueuer");\n'
            '        ProfileCollectionAdditions profileCollectionAdditions =\n'
            '            ProfileCollectionAdditions.create(appView);\n'
            '        ImmediateAppSubtypingInfo subtypingInfo = ImmediateAppSubtypingInfo.create(appView);\n'
            '        buildRootSet(appView, subtypingInfo, synthesizedProguardRules, executorService);\n'
            '        buildMainDexRootSet(appView, subtypingInfo, executorService);\n'
            '        timing.end();',
            '        timing.begin("Before enqueuer");\n'
            '        ProfileCollectionAdditions profileCollectionAdditions =\n'
            '            ProfileCollectionAdditions.create(appView);\n'
            '        R8PhaseProfiler.begin("root-set-build");\n'
            '        ImmediateAppSubtypingInfo subtypingInfo = ImmediateAppSubtypingInfo.create(appView);\n'
            '        buildRootSet(appView, subtypingInfo, synthesizedProguardRules, executorService);\n'
            '        buildMainDexRootSet(appView, subtypingInfo, executorService);\n'
            '        R8PhaseProfiler.end("root-set-build", appView.appInfo().classes().size());\n'
            '        timing.end();',
            "root-set build",
        ),
        (
            '        timing.begin("Enqueuer");\n'
            '        runEnqueuer(\n'
            '            annotationRemoverBuilder,\n'
            '            executorService,\n'
            '            appView,\n'
            '            profileCollectionAdditions,\n'
            '            subtypingInfo,\n'
            '            keepDeclarations);\n'
            '        timing.end();',
            '        timing.begin("Enqueuer");\n'
            '        R8PhaseProfiler.begin("initial-enqueuer");\n'
            '        runEnqueuer(\n'
            '            annotationRemoverBuilder,\n'
            '            executorService,\n'
            '            appView,\n'
            '            profileCollectionAdditions,\n'
            '            subtypingInfo,\n'
            '            keepDeclarations);\n'
            '        R8PhaseProfiler.end("initial-enqueuer", appView.appInfo().classes().size());\n'
            '        timing.end();',
            "initial enqueuer",
        ),
        (
            '      if (options.getKeepRadiusOptions().shouldExitEarly()) {\n'
            '        if (options.isPrintTimesReportingEnabled()) {\n'
            '          timing.endAll().report();\n'
            '        }\n'
            '        return;\n'
            '      }',
            '      if (options.getKeepRadiusOptions().shouldExitEarly()) {\n'
            '        if (options.isPrintTimesReportingEnabled()) {\n'
            '          timing.endAll().report();\n'
            '        }\n'
            '        R8PhaseProfiler.end("initial-tree-shaking", appView.appInfo().classes().size());\n'
            '        return;\n'
            '      }',
            "early tree-shaking exit",
        ),
        (
            '      timing.end();\n'
            '      timing.end();\n'
            '      timing.begin("Run center tasks");',
            '      timing.end();\n'
            '      R8PhaseProfiler.end("initial-tree-shaking", appView.appInfo().classes().size());\n'
            '      timing.end();\n'
            '      timing.begin("Run center tasks");\n'
            '      R8PhaseProfiler.begin("graph-and-method-preparation");',
            "initial tree-shaking end and center tasks begin",
        ),
        (
            '      timing.time("AppliedGraphLens construction", appView::flattenGraphLenses);\n'
            '      timing.end();',
            '      R8PhaseProfiler.begin("graph-lens-flatten");\n'
            '      timing.time("AppliedGraphLens construction", appView::flattenGraphLenses);\n'
            '      R8PhaseProfiler.end("graph-lens-flatten", appView.appInfo().classes().size());\n'
            '      timing.end();\n'
            '      R8PhaseProfiler.end("graph-and-method-preparation", appView.appInfo().classes().size());',
            "graph-lens flatten",
        ),
        (
            '      options.dumpHeap("pre-convert");\n\n'
            '      new PrimaryR8IRConverter(appViewWithLiveness, timing, enableListIterationRewriter)\n'
            '          .optimize(appViewWithLiveness, executorService);\n'
            '      assert LirConverter.verifyLirOnly(appView);',
            '      options.dumpHeap("pre-convert");\n\n'
            '      R8PhaseProfiler.begin("ir-optimization");\n'
            '      new PrimaryR8IRConverter(appViewWithLiveness, timing, enableListIterationRewriter)\n'
            '          .optimize(appViewWithLiveness, executorService);\n'
            '      R8PhaseProfiler.end("ir-optimization", appView.appInfo().classes().size());\n'
            '      assert LirConverter.verifyLirOnly(appView);',
            "IR optimization",
        ),
        (
            '      if (options.shouldRerunEnqueuer()) {\n'
            '        timing.begin("Post optimization code stripping");\n'
            '        try {',
            '      if (options.shouldRerunEnqueuer()) {\n'
            '        timing.begin("Post optimization code stripping");\n'
            '        R8PhaseProfiler.begin("post-optimization-tree-shaking");\n'
            '        try {',
            "post-optimization tree-shaking begin",
        ),
        (
            '        } finally {\n'
            '          timing.end();\n'
            '        }\n\n'
            '        if (appView.options().protoShrinking().isProtoShrinkingEnabled()) {',
            '        } finally {\n'
            '          timing.end();\n'
            '          R8PhaseProfiler.end("post-optimization-tree-shaking", appView.appInfo().classes().size());\n'
            '        }\n\n'
            '        if (appView.options().protoShrinking().isProtoShrinkingEnabled()) {',
            "post-optimization tree-shaking end",
        ),
        (
            '      R8LibraryDesugaring.runIfNecessary(appView, executorService, timing);',
            '      R8PhaseProfiler.begin("library-desugaring");\n'
            '      R8LibraryDesugaring.runIfNecessary(appView, executorService, timing);\n'
            '      R8PhaseProfiler.end("library-desugaring", appView.appInfo().classes().size());',
            "library desugaring",
        ),
        (
            '      LirConverter.finalizeLirToOutputFormat(appView, timing, executorService);\n'
            '      LirConverter.finalizeClasspathLirToOutputFormat(appView, timing, executorService);',
            '      R8PhaseProfiler.begin("dex-finalization");\n'
            '      LirConverter.finalizeLirToOutputFormat(appView, timing, executorService);\n'
            '      LirConverter.finalizeClasspathLirToOutputFormat(appView, timing, executorService);\n'
            '      R8PhaseProfiler.end("dex-finalization", appView.appInfo().classes().size());',
            "DEX finalization",
        ),
        (
            '      // Generate the resulting application resources.\n'
            '      writeKeepDeclarationsToConfigurationConsumer(keepDeclarations);\n'
            '      writeApplication(appView, inputApp, executorService, timing);\n'
            '      ResourceWriter.legacyWriteResources(appView, dexFileContent);',
            '      // Generate the resulting application resources.\n'
            '      R8PhaseProfiler.begin("dex-output-write");\n'
            '      writeKeepDeclarationsToConfigurationConsumer(keepDeclarations);\n'
            '      writeApplication(appView, inputApp, executorService, timing);\n'
            '      R8PhaseProfiler.end("dex-output-write", appView.appInfo().classes().size());\n'
            '      R8PhaseProfiler.begin("resource-output");\n'
            '      ResourceWriter.legacyWriteResources(appView, dexFileContent);\n'
            '      R8PhaseProfiler.end("resource-output", appView.appInfo().classes().size());',
            "DEX and resource output",
        ),
    ]

    for old, new, description in replacements:
        count = text.count(old)
        if count != 1:
            raise SystemExit(f"Expected exactly one {description} anchor, found {count}")
        text = text.replace(old, new, 1)

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(text, encoding="utf-8")
    print(f"R8_SOURCE_SHA256={source_sha256}")
    print(f"INSTRUMENTED_R8_SOURCE_SHA256={hashlib.sha256(text.encode('utf-8')).hexdigest()}")
    print(f"INSTRUMENTATION_ANCHORS={len(replacements)}")


if __name__ == "__main__":
    main()