#!/usr/bin/env python3
"""Run the same preflight gates locally and in GitHub Actions."""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from fnmatch import fnmatchcase
import json
import os
from pathlib import Path
import platform
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
from typing import Iterable, Mapping, Sequence
import xml.etree.ElementTree as ET


REPO_ROOT = Path(__file__).resolve().parents[1]
JAVA_REQUIRED_TESTS = (
    ("featurecat.lizzie.logging.LoggingProviderSmokeIT", "shadedArtifactWritesOneProviderEvent"),
)
WINDOWS_JAVA_REQUIRED_TESTS = (
    ("featurecat.lizzie.analysis.remote.PlatformCredentialStoreTest",
     "windowsDpapiRoundTripsAcrossRealNativeCalls"),
)

# CI runs each part of these groups as a job of its own. "rest" is whatever the lists of the other
# parts leave out (packages and one class for java, DESKTOP_RACE_METHODS for desktop), so a new test
# class runs in exactly one part without being registered here.
GROUP_PARTS = {"java": ("engine", "lifecycle-1", "lifecycle-2", "rest"), "desktop": ("races", "rest")}
JAVA_ENGINE_PACKAGES = ("featurecat.lizzie.analysis", "featurecat.lizzie.util")
# One of the engine classes takes longer than all the others together, so two jobs share its methods.
# The first runs those whose names end in one of these letters, about half of the time, and the
# second whatever the first leaves out.
JAVA_LIFECYCLE_CLASS = "featurecat.lizzie.analysis.EngineManagerLifecycleReservationTest"
JAVA_LIFECYCLE_PARTS = ("lifecycle-1", "lifecycle-2")
JAVA_LIFECYCLE_FIRST_ENDINGS = "abcde"
# Naming any exclude drops Surefire's own default, which leaves nested classes out.
SUREFIRE_DEFAULT_EXCLUDE = "**/*$*"
# The class names Surefire and Failsafe run when a build names no includes.
SUREFIRE_CLASS_NAMES = ("Test*", "*Test", "*Tests", "*TestCase")
FAILSAFE_CLASS_NAMES = ("IT*", "*IT", "*ITCase")
JUNIT_TEST_ANNOTATION = re.compile(r"^\s*@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b", re.M)
JAVA_METHOD_NAME = re.compile(r"^\s*[\w<>?,\[\] ]+ (\w+)\(", re.M)


@dataclass(frozen=True)
class TestSelection:
    required_cases: tuple[str, ...]
    whole_class: bool = True


def required_test_cases(selections: Mapping[str, TestSelection]) -> tuple[tuple[str, str], ...]:
    return tuple(
        (classname, case)
        for classname, selection in selections.items()
        for case in selection.required_cases
    )


def matches_class_name(classname: str, patterns: Sequence[str]) -> bool:
    return any(fnmatchcase(classname.rsplit(".", 1)[-1], pattern) for pattern in patterns)


def java_parts(classname: str) -> tuple[str, ...]:
    """Name the part of the java group that runs a test class, or the two that share it."""
    if matches_class_name(classname, FAILSAFE_CLASS_NAMES):
        return ("rest",)  # Failsafe runs nowhere else.
    if classname == JAVA_LIFECYCLE_CLASS:
        return JAVA_LIFECYCLE_PARTS
    engine = classname.startswith(tuple(f"{package}." for package in JAVA_ENGINE_PACKAGES))
    return ("engine",) if engine else ("rest",)


def java_lifecycle_part(method: str) -> str:
    """Name the part that runs a method of JAVA_LIFECYCLE_CLASS."""
    return JAVA_LIFECYCLE_PARTS[0 if method.endswith(tuple(JAVA_LIFECYCLE_FIRST_ENDINGS)) else 1]


def java_part_arguments(part: str) -> tuple[str, ...]:
    trees = [package.replace(".", "/") for package in JAVA_ENGINE_PACKAGES]
    if part == "engine":
        lifecycle = JAVA_LIFECYCLE_CLASS.replace(".", "/") + ".java"
        includes = [f"{tree}/**/{name}.java" for tree in trees for name in SUREFIRE_CLASS_NAMES]
        excludes = [SUREFIRE_DEFAULT_EXCLUDE, lifecycle]
        return (f"-Dsurefire.includes={','.join(includes)}", f"-Dsurefire.excludes={','.join(excludes)}",
                "-DskipITs=true")
    if part in JAVA_LIFECYCLE_PARTS:
        first = JAVA_LIFECYCLE_CLASS + "#" + "+".join(f"*{letter}" for letter in JAVA_LIFECYCLE_FIRST_ENDINGS)
        methods = first if part == JAVA_LIFECYCLE_PARTS[0] else f"{JAVA_LIFECYCLE_CLASS},!{first}"
        return (f"-Dtest={methods}", "-DskipITs=true")
    if part == "rest":
        excludes = [SUREFIRE_DEFAULT_EXCLUDE, *(f"{tree}/**" for tree in trees)]
        return (f"-Dsurefire.excludes={','.join(excludes)}", "-DskipITs=false")
    return ("-DskipITs=false",)


def java_test_classes(test_root: Path) -> set[str]:
    """The classes under test_root that Surefire or Failsafe run by name and that hold a test."""
    names = SUREFIRE_CLASS_NAMES + FAILSAFE_CLASS_NAMES
    return {
        ".".join(path.relative_to(test_root).with_suffix("").parts)
        for path in test_root.rglob("*.java")
        if matches_class_name(path.stem, names)
        and JUNIT_TEST_ANNOTATION.search(path.read_text(encoding="utf-8"))
    }


def java_test_methods(source: str) -> set[str]:
    """The names of the methods that hold a test in the source of a class."""
    return {JAVA_METHOD_NAME.search(source, test.end())[1] for test in JUNIT_TEST_ANNOTATION.finditer(source)}


def require_java_part_reports(part: str, target: Path, test_root: Path) -> None:
    """Reject a part that left out a class or method of its own or ran one of another part's."""
    reported = {
        path.name.removeprefix("TEST-").removesuffix(".xml").split("$", 1)[0]: path
        for directory in ("surefire-reports", "failsafe-reports")
        for path in (target / directory).glob("TEST-*.xml")
    }
    missing = {name for name in java_test_classes(test_root) if part in java_parts(name)} - reported.keys()
    foreign = {name for name in reported if part not in java_parts(name)}
    details = []
    if missing:
        details.append("classes without a report: " + ", ".join(sorted(missing)))
    if foreign:
        details.append("classes of another part: " + ", ".join(sorted(foreign)))
    if part in JAVA_LIFECYCLE_PARTS and JAVA_LIFECYCLE_CLASS in reported:
        source = test_root / (JAVA_LIFECYCLE_CLASS.replace(".", "/") + ".java")
        methods = {name for name in java_test_methods(source.read_text(encoding="utf-8"))
                   if java_lifecycle_part(name) == part}
        ran = {case.get("name", "").split("(", 1)[0]
               for case in ET.parse(reported[JAVA_LIFECYCLE_CLASS]).iter("testcase")}
        if methods - ran:
            details.append("methods without a report: " + ", ".join(sorted(methods - ran)))
        if ran - methods:
            details.append("methods of another part: " + ", ".join(sorted(ran - methods)))
    if details:
        raise RuntimeError(f"The {part} part of the java group ran other tests than its own: " + "; ".join(details))


def surefire_test_selection(selections: Mapping[str, TestSelection]) -> str:
    selectors = []
    for classname, selection in selections.items():
        selector = classname.rsplit(".", 1)[-1]
        if not selection.whole_class:
            methods = dict.fromkeys(case.split("(", 1)[0] for case in selection.required_cases)
            if not methods:
                raise ValueError(f"Method selection requires at least one case: {classname}")
            selector += "#" + "+".join(methods)
        selectors.append(selector)
    return ",".join(selectors)


# Declare each selected class once. Whole-class selections also run non-required cases;
# method selections derive their Maven selector from the required invocation names.
DESKTOP_TESTS = {
    "featurecat.lizzie.analysis.SshSharedDiagnosticIntegrationTest": TestSelection((
        "savedJavaSshFailureWindowKeepsLocalOutputSeparateFromCopyAndZip",
        "runtimeSshFailureShowsTheLastErrorLocallyAndOmitsItFromTheBundle",
    ), whole_class=False),
    "featurecat.lizzie.rules.ManualScoreResultTest": TestSelection((
        "drawsDisplayConfirmAndReopenAcrossRulesLanguagesAndThemes",
        "winsRetainMarginsColorsAndRuleToggleRecalculatesTheConfirmedResult",
    )),
    "featurecat.lizzie.gui.FunctionSearchNavigationTest": TestSelection((
        "navigationPreservesRealStateAcrossNativeAndCustomMenus",
    )),
    "featurecat.lizzie.gui.ConfigDialog2NavigationTest": TestSelection((
        "blackWinrateRemainsReachableAcrossRebuildsAndRecreation",
    )),
    "featurecat.lizzie.gui.FunctionSearchInputTest": TestSelection((
        "koreanInputChain",
        "chineseInputChain",
        "englishInputChain",
    )),
    "featurecat.lizzie.gui.OfflineBoardAcceptanceTest": TestSelection((
        "editsAndImportsWithNoEngine",
    )),
    "featurecat.lizzie.gui.OfflineWinrateNavigationAcceptanceTest": TestSelection((
        "opensAndNavigatesSgfBeforeAnyEngineHasStarted",
    )),
    "featurecat.lizzie.gui.RetiredZhiziStartupDesktopTest": TestSelection((
        "startsWithoutTheRetiredEngineAndForgetsItsStoredLogin",
    )),
    "featurecat.lizzie.gui.RetiredAiCommentaryStartupDesktopTest": TestSelection((
        "firstStartDeletesTheRememberedKeyAndTheSettingsFile",
    )),
    "featurecat.lizzie.gui.RetiredCaptureTsumeGoStartupDesktopTest": TestSelection((
        "firstStartRemovesTheExtractedHelperAndItsSettings",
    )),
    "featurecat.lizzie.gui.RetiredStrengthStartupDesktopTest": TestSelection((
        "firstStartRemovesThePolicyCacheAndItsSetting",
    )),
    "featurecat.lizzie.gui.VariationTreePublicationTest": TestSelection((
        "onlyCurrentTreeCanPublish",
    )),
    "featurecat.lizzie.gui.VariationTreeInvalidationTest": TestSelection((
        "branchReorderAndLiveFirstSyncRespectCurrentTree",
    )),
    "featurecat.lizzie.rules.AutomaticSaveSafetyTest": TestSelection((
        "closingOverwriteDialogPreservesSavedGame",
        "decliningOverwritePreservesSavedGame",
        "confirmingOverwriteReplacesSavedGame",
    ), whole_class=False),
    "featurecat.lizzie.gui.SetKataRulesWindowTest": TestSelection((
        "unchangedTerritoryRulesRoundTripWithoutRewritingHiddenFields",
        "presetButtonsComposeExactPresetsAndTerritoryLocksFriendlyPass",
        "confirmSavesStartupRulesAndClosesAfterMatchingReadback",
        "confirmClosesWhenTheOperationCompletesAfterItsConfirmedSnapshot",
    )),
    "featurecat.lizzie.gui.RulesQuickSwitchDesktopTest": TestSelection((
        "captionPresetsConvergeTheCurrentGameAndKeepHandicapDefaultsAndStaleMenusSafe",
    )),
    "featurecat.lizzie.gui.AnalysisReadabilityDesktopTest": TestSelection((
        "nameWinratesAndMoveSummaryRemainReadableAndInteractive",
    )),
    "featurecat.lizzie.gui.AnalysisWindowLifecycleDesktopTest": TestSelection((
        *tuple(
            f"closedWindowsReleaseTimersAndReopenCleanly(String)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.AnalysisTableRefreshDesktopTest": TestSelection((
        *tuple(
            f"preparedRowsStayConsistentAndRefreshFromRealEvents(String)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.BlunderSidebarPersistenceDesktopTest": TestSelection((
        *tuple(
            f"savesAndRestartsWithCurrentAndLegacyPreferences(boolean)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.StartupCommentLayoutDesktopTest": TestSelection((
        *tuple(
            f"createsAndUpdatesCommentsOnEdt(boolean)[{invocation}]"
            for invocation in range(1, 3)
        ),
        *tuple(
            f"propagatesWindowConstructionFailureToCaller(boolean)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.SgfMarkupEditingDesktopTest": TestSelection((
        "editsMarksWithoutSplittingLabelsOrRemovingOtherSgfProperties",
    )),
    "featurecat.lizzie.gui.SgfStringImportDesktopTest": TestSelection((
        "largeFilePasteAndOnlineImportsAgreeAndRespectReplacementConfirmation",
    )),
    "featurecat.lizzie.gui.TencentKifuRequestDesktopTest": TestSelection((
        "responsesStayWithTheirRequestAndFailedPagesCanRetry",
    )),
    "featurecat.lizzie.gui.KataGoSetupReadinessDesktopTest": TestSelection((
        "setupWaitsBeyondThirtyFiveSecondsThenDisplaysTheCommittedEngine",
    )),
    "featurecat.lizzie.gui.SgfCopyDesktopTest": TestSelection((
        "copiesTheClickTimeSnapshotAndOnlyPublishesTheLatestRequest",
        "copyBurstPublishesTheLatestClickWithoutQueueRejection",
    )),
    "featurecat.lizzie.gui.ToolbarSettingsDesktopTest": TestSelection((
        *tuple(
            f"toolbarSettingsStayReachableAndPreserveAnalysis(String)[{invocation}]"
            for invocation in range(1, 4)
        ),
    )),
    "featurecat.lizzie.gui.BenchmarkMeasurementDesktopTest": TestSelection((
        *tuple(
            f"resultCardsKeepMeasuredSettingsAndRecommendationStatusVisible(String)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.SetKataEnginesHitTest": TestSelection((
        "threadCheckboxReceivesMouseAtEverySupportedFontSize",
        "acknowledgedOverrideReopensCheckedAndLateQueryKeepsDraft",
        "autoloadSelectedDraftsStayUneditedWhenOnlyThreadsChange",
        "dedicatedPdaControlsRemainReadableAndReachableAtEverySupportedFontSize",
        *tuple(
            f"dedicatedPdaRejectsInvalidDraftsBeforeChangingPreferencesOrEngine(boolean)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.SetKataPDAParameterTest": TestSelection(()),
    "featurecat.lizzie.gui.RulesDialogLayoutTest": TestSelection((
        "bothEditorsFitTranslationsAndFontSizes",
    )),
    "featurecat.lizzie.gui.EngineFailedMessageLayoutTest": TestSelection((
        "cmdDiagnosticButtonRejectsSshCommandsAtDialogBoundary",
        "contributionDialogKeepsLocalCmdWithoutDisplayingTheExecutablePath",
    ), whole_class=False),
    "featurecat.lizzie.gui.VariationPreviewVisibilityTest": TestSelection((
        "candidateMarkersRemainUntilCompletePreviewAndCancellationRejectsOldImages",
    )),
    "featurecat.lizzie.gui.KataGoAutoSetupCatalogRegressionTest": TestSelection((
        "answerDuringAClickStartsNoOtherDownload",
        "answerWhileTheUserDeselectsIsNoPick",
    )),
    "featurecat.lizzie.gui.OfficialStrongestModelDesktopTest": TestSelection((
        "refreshedStrongestIsOptionalAndNeverReplacesTheActiveUserProfile",
    )),
    "featurecat.lizzie.gui.SavedGameLoadDesktopTest": TestSelection((
        "failedSavedListOpensPreserveCurrentGameAndAllowRetry",
        "previewReadsKeepListResponsiveAndRetireStaleImages",
        *tuple(
            f"unavailablePreviewsKeepSavedGamesUsable(String)[{invocation}]"
            for invocation in range(1, 3)
        ),
    )),
    "featurecat.lizzie.gui.SavedGameSaveDesktopTest": TestSelection((
        "pendingSaveKeepsTheListResponsiveAndPublishesAfterDiskCompletion",
    )),
    "featurecat.lizzie.gui.ShutdownSaveRaceDesktopTest": TestSelection((
        "pendingSaveFailureKeepsItsContractAndProtectsSecondaryDiagnosticSinks",
        *tuple(
            f"editsDuringExitSaveCancelShutdownAndRetrySavesCurrentGame(String)[{invocation}]"
            for invocation in range(1, 7)
        ),
        *tuple(
            f"explicitAnalysisInvalidationDuringExitSaveCancelsShutdown(String)[{invocation}]"
            for invocation in range(1, 5)
        ),
        *tuple(
            f"ordinaryAnalysisUpdatesDuringExitSaveDoNotCancelShutdown(String)[{invocation}]"
            for invocation in range(1, 7)
        ),
        "commentEditOverlappingAnalysisDuringExitSaveCancelsShutdown",
        "unchangedCommentEditorAfterAnalysisUpdateDoesNotCancelShutdown",
    )),
    "featurecat.lizzie.gui.EngineGameSaveDesktopTest": TestSelection((
        "failedSaveKeepsKoreanRetryAndStopReachableAfterEnginesRetire",
    )),
    "featurecat.lizzie.gui.ThemeSaveDesktopTest": TestSelection((
        "failedThemeSavePreservesFilesAndAllowsRetry",
        "failedColorResetKeepsDialogOpenAndAllowsRetry",
    )),
    "featurecat.lizzie.gui.AnalysisProgressDesktopTest": TestSelection((
        "progressWindowShowsGraphBeforeAnalysisCompletes",
    )),
    "featurecat.lizzie.gui.WholeGameAnalysisDialogLayoutTest": TestSelection((
        "runningMetadataFitsTheInitialDialogWithoutAnOrdinaryScrollbar",
        "localizedProgressAndControlsRemainVisibleAtCommonDpiScales",
        "customVisitSelectionShowsAnEditableBoundedValue",
        "startCommitsTypedCustomVisitsAndRejectsAnUncommittedOutOfRangeValue",
        "selectedReusePolicyReachesStartAndRejectsAnEstimateForTheOtherPolicy",
        "displayedPositionSourceRefreshesAndItsTimerStopsWhenHiddenOrDisposed",
        "savedCompletionPreservesForegroundOwnership",
    )),
    "featurecat.lizzie.gui.EngineGameParameterControlsTest": TestSelection((
        "gameMenuOffersThePanelWhileAnAnalysisGameIsRunningOrPaused",
        "gameMenuHidesThePanelOutsideAnAnalysisGame",
    )),
    "featurecat.lizzie.gui.EngineGameParametersDialogTest": TestSelection((
        "koreanFieldsHaveDistinctLabelsAndSupportTabEnterAndEscape",
        "okWaitsForEveryConfirmationWithoutChangingThePanelThenCloses",
        "failureKeepsThePanelOpenAndASuccessfulRetryClosesIt",
        "repeatedOkCannotDismissAnUnconfirmedRequestOrHideItsFailure",
        "okWithoutEditsAndEscCloseWithoutSendingAndDropTheDraft",
        "panelShrinksBackAfterATemporaryLabelUnlessTheUserResizedIt",
    )),
    "featurecat.lizzie.gui.NewEngineGameParametersDesktopTest": TestSelection((
        "openingDialogRejectsInvalidDraftsThenPersistsAndCapturesPositions",
    )),
    "featurecat.lizzie.gui.MessageThemeTest": TestSelection((
        "localizedMessagesFitTheirContentAndEscapeClosesTheModalAtEveryFontSize",
    )),
    "featurecat.lizzie.gui.EngineStartupDiagnosticsDesktopTest": TestSelection((
        "failureSurvivesInWindowLogClipboardAndZipAtHighDpi",
        "dllOutputSurvivesActualWindowLogClipboardAndZip",
    )),
    "featurecat.lizzie.gui.EngineSynchronizationFailureDesktopTest": TestSelection((
        "basicSynchronizationFailureSurvivesWindowClipboardAndExport",
    )),
    "featurecat.lizzie.gui.PerformanceActionsDesktopTest": TestSelection((
        *tuple(
            f"performanceActionsFitAtEachScale(String)[{invocation}]"
            for invocation in range(1, 4)
        ),
    )),
}

# Repeat actual worker/EDT and window-lifecycle boundaries after the full desktop pass.
# Empty method tuples select the whole class; parameter invocations remain individually required.
DESKTOP_RACE_METHODS = {
    "featurecat.lizzie.gui.StartupCommentLayoutDesktopTest": ("createsAndUpdatesCommentsOnEdt",),
    "featurecat.lizzie.gui.ShutdownSaveRaceDesktopTest": (),
    "featurecat.lizzie.gui.AnalysisWindowLifecycleDesktopTest": (),
    "featurecat.lizzie.gui.VariationTreePublicationTest": (),
    "featurecat.lizzie.gui.VariationTreeInvalidationTest": (),
    "featurecat.lizzie.gui.SavedGameSaveDesktopTest": (),
}
DESKTOP_RACE_TESTS = {
    classname: TestSelection(
        tuple(case for case in DESKTOP_TESTS[classname].required_cases
              if not methods or case.split("(", 1)[0] in methods),
        whole_class=not methods,
    )
    for classname, methods in DESKTOP_RACE_METHODS.items()
}


def desktop_part_tests(part: str) -> dict[str, TestSelection]:
    """The desktop classes of one part: those with race repeats, or all the others."""
    return {
        classname: selection for classname, selection in DESKTOP_TESTS.items()
        if part == "all" or (classname in DESKTOP_RACE_METHODS) == (part == "races")
    }


ENGINE_PROCESS_TESTS = {
    "featurecat.lizzie.gui.EngineProcessSmokeTest": TestSelection((
        "restoresSnapshotAnalyzesAndQuits",
    ), whole_class=False),
    "featurecat.lizzie.gui.EngineProcessFailureTest": TestSelection((
        "rejectsSnapshotErrorWithoutTailOrAnalysis",
        "retiresSnapshotTimeoutAndRejectsLateResponse",
        "recoversSnapshotAfterPeerCrash",
        "isolatesLateOutputAfterEngineSwitch",
        "drainsPeerPipeBurstAndRemainsResponsive",
        "cleansUpPeerThatRefusesQuit",
    ), whole_class=False),
    "featurecat.lizzie.gui.ContributeStartupDesktopTest": TestSelection((
        "externalSshResultReadKeepsSuccessfulResultsAndProtectsReadFailures",
        "serverRejectionUsesOneLaunchAndRetainsFailure",
        "outputOrderingReadinessAndRetryBudget",
        "stderrEofKeepsProcessAliveUntilExitOrFatalError",
        "stopRestartAndValidGameDisplay",
        "permanentOutputSurvivesPausedEdt",
        "normalExitSurvivesPausedEdtWithoutMaskingFailures",
        "queuedGamesSurviveCleanExitButNotReplacement",
        "modalNotificationsDoNotBlockDrainOrStopReplacement",
    )),
    "featurecat.lizzie.gui.ContributionLocalClearDesktopTest": TestSelection((
        *tuple(
            f"contributionClearsLocallyAndHonorsRealOccupancy(String)[{invocation}]"
            for invocation in range(1, 4)
        ),
    )),
    "featurecat.lizzie.analysis.ContributeCertificateRecoveryTest": TestSelection((
        "remoteCommandsNeverAcquireClientCertificatePaths",
        "pureCommandsRemainUserOwned",
        "localRecoveryUsesCertificateBesideExecutable",
    )),
    "featurecat.lizzie.gui.ContributeSavedEngineSelectionDesktopTest": TestSelection((
        "selectSavedEngineSaveReloadAndStartContribution",
    )),
    "featurecat.lizzie.gui.ContributeSshShutdownDesktopTest": TestSelection((
        "stopsRemoteChildrenOnUserStopFatalErrorAndRetry",
    )),
    # FIFO result files need mkfifo. Windows hosts never select this class, so its OS condition
    # cannot leave a skipped case inside a required class there.
    **({} if sys.platform == "win32" else {
        "featurecat.lizzie.gui.ContributeFifoResultDesktopTest": TestSelection((
            "fifoResultsLeaveWorkersAvailableForFollowingGames",
        )),
    }),
}

TENSORRT_UI_TESTS = {
    "featurecat.lizzie.gui.TensorRtRepairAcceptanceTest": TestSelection((
        "englishRepairFlow",
        "chineseRepairFlow",
    ), whole_class=False),
}

NATIVE_CLIPBOARD_TESTS = {
    "featurecat.lizzie.gui.SgfCopyDesktopTest": DESKTOP_TESTS[
        "featurecat.lizzie.gui.SgfCopyDesktopTest"
    ],
    "featurecat.lizzie.gui.ClipboardCopyTest": TestSelection((
        "copyBurstRetiresQueuedWorkAndReleasesEveryWatch",
        "latestSerializationFailureReleasesWatchAndAllowsRetry",
        "unchangedClipboardPublishesAndClosesOnce",
        "nativeChangePreservesNewContents",
        "supersedingRequestReleasesOldWatchWithoutClosingNewOne",
        "failedOrCancelledOperationClosesWithoutPublishing",
        "observationFailureRejectsPublicationAndReleasesResources",
        "nativeWriteFailureReleasesResourcesAndPropagates",
    )),
}

DESKTOP_REQUIRED_TESTS = required_test_cases(DESKTOP_TESTS)
DESKTOP_RACE_REQUIRED_TESTS = required_test_cases(DESKTOP_RACE_TESTS)
ENGINE_PROCESS_REQUIRED_TESTS = required_test_cases(ENGINE_PROCESS_TESTS)
TENSORRT_UI_REQUIRED_TESTS = required_test_cases(TENSORRT_UI_TESTS)
NATIVE_CLIPBOARD_REQUIRED_TESTS = required_test_cases(NATIVE_CLIPBOARD_TESTS)


PY_COMPILE_FILES = (
    "scripts/assemble_windows_dual_cuda.py",
    "scripts/test_assemble_windows_dual_cuda.py",
    "scripts/katago_source_targets.py",
    "scripts/audit_katago_source_bundle.py",
    "scripts/test_audit_katago_source_bundle.py",
    "scripts/prepare_cpu_engine_acceptance.py",
    "scripts/test_prepare_cpu_engine_acceptance.py",
    "scripts/test_run_acceptance.py",
    "scripts/build_katago_cuda_dependencies.py",
    "scripts/test_build_katago_cuda.py",
    "scripts/build_katago_tensorrt_dependencies.py",
    "scripts/build_katago_rocm_dependencies.py",
    "scripts/test_build_katago_rocm.py",
    "scripts/test_build_katago_tensorrt.py",
    "scripts/build_katago_directml_dependencies.py",
    "scripts/build_katago_openvino_dependencies.py",
    "scripts/test_build_katago_openvino.py",
    "scripts/test_build_katago_directml.py",
    "scripts/build_katago_source.py",
    "scripts/build_katago_windows_dependencies.py",
    "scripts/package_katago_source_windows.py",
    "scripts/test_build_katago_windows.py",
    "scripts/build_katago_linux_dependencies.py",
    "scripts/package_katago_source_linux.py",
    "scripts/test_build_katago_linux.py",
    "scripts/build_katago_linux_cuda_dependencies.py",
    "scripts/package_katago_source_linux_cuda.py",
    "scripts/test_build_katago_linux_cuda.py",
    "scripts/build_katago_macos_dependencies.py",
    "scripts/test_build_katago_macos_dependencies.py",
    "scripts/package_katago_source_macos.py",
    "scripts/test_package_katago_source_macos.py",
    "scripts/probe_katago_focus.py",
    "scripts/test_build_katago_source.py",
    "scripts/katago_asset_catalog.py",
    "scripts/validate_kg_metadata.py",
    "scripts/test_katago_asset_catalog.py",
    "scripts/test_validate_kg_metadata.py",
    "scripts/stage_katago_source_release.py",
    "scripts/pin_custom_cuda_assets.py",
    "scripts/test_pin_custom_cuda_assets.py",
    "scripts/audit_katago_linux_compatibility.py",
    "scripts/test_audit_katago_linux_compatibility.py",
    "scripts/prepare_katago_source_assets.py",
    "scripts/test_prepare_katago_source_assets.py",
    "scripts/test_stage_katago_source_release.py",
    "scripts/test_probe_katago_focus.py",
    "scripts/audit_katago_binary_version.py",
    "scripts/audit_katago_package_metadata.py",
    "scripts/macos_bundle_version.py",
    "scripts/macos_katago_bundle.py",
    "scripts/package_runtime_tools.py",
    "scripts/prepare_bundled_jcef.py",
    "scripts/validate_readboard_bundle.py",
    "scripts/test_readboard_packaging.py",
    "scripts/prepare_bundled_nvidia_runtime.py",
    "scripts/prefer_ubuntu_apt_mirror.py",
    "scripts/test_prefer_ubuntu_apt_mirror.py",
    "scripts/release_asset_provenance.py",
    "scripts/release_asset_topology.py",
    "scripts/run_local_ci.py",
    "scripts/summarize_jfr.py",
    "scripts/measure_analysis.py",
    "scripts/test_measure_analysis.py",
    "scripts/summarize_measured_analysis.py",
    "scripts/test_summarize_measured_analysis.py",
    "scripts/test_audit_katago_binary_version.py",
    "scripts/test_audit_katago_package_metadata.py",
    "scripts/test_macos_drag_dmg_script.py",
    "scripts/test_macos_bundle_version.py",
    "scripts/test_macos_katago_bundle.py",
    "scripts/test_prepare_bundled_nvidia_runtime.py",
    "scripts/test_workflow_contracts.py",
    "scripts/test_release_asset_provenance.py",
    "scripts/test_release_asset_topology.py",
    "scripts/test_run_local_ci.py",
    "scripts/test_validate_windows_release_assets.py",
    "scripts/test_validate_release_workflow_identity.py",
    "scripts/upload_release_assets.py",
    "scripts/test_upload_release_assets.py",
    "scripts/verify_saved_release_assets.py",
    "scripts/test_verify_saved_release_assets.py",
    "scripts/test_windows_launcher_packaging.py",
    "scripts/test_windows_ci_diagnostics.py",
    "scripts/validate_windows_release_assets.py",
    "scripts/validate_release_workflow_identity.py",
)

DIRECT_PYTHON_TESTS = (
    "scripts/test_assemble_windows_dual_cuda.py",
    "scripts/test_pin_custom_cuda_assets.py",
    "scripts/test_measure_analysis.py",
    "scripts/test_audit_katago_source_bundle.py",
    "scripts/test_audit_katago_linux_compatibility.py",
    "scripts/test_prepare_katago_source_assets.py",
    "scripts/test_prepare_cpu_engine_acceptance.py",
    "scripts/test_run_acceptance.py",
    "scripts/test_build_katago_cuda.py",
    "scripts/test_build_katago_tensorrt.py",
    "scripts/test_build_katago_rocm.py",
    "scripts/test_build_katago_directml.py",
    "scripts/test_build_katago_openvino.py",
    "scripts/test_build_katago_windows.py",
    "scripts/test_build_katago_linux.py",
    "scripts/test_build_katago_linux_cuda.py",
    "scripts/test_build_katago_source.py",
    "scripts/test_katago_asset_catalog.py",
    "scripts/test_stage_katago_source_release.py",
    "scripts/test_build_katago_macos_dependencies.py",
    "scripts/test_package_katago_source_macos.py",
    "scripts/test_probe_katago_focus.py",
    "scripts/test_audit_katago_binary_version.py",
    "scripts/test_audit_katago_package_metadata.py",
    "scripts/test_macos_drag_dmg_script.py",
    "scripts/test_macos_bundle_version.py",
    "scripts/test_macos_katago_bundle.py",
    "scripts/test_prepare_bundled_jcef.py",
    "scripts/test_readboard_packaging.py",
    "scripts/test_prepare_bundled_nvidia_runtime.py",
    "scripts/test_windows_launcher_packaging.py",
    "scripts/test_summarize_measured_analysis.py",
)

UNITTEST_MODULES = (
    "scripts.test_prefer_ubuntu_apt_mirror",
    "scripts.test_release_asset_provenance",
    "scripts.test_release_asset_topology",
    "scripts.test_run_local_ci",
    "scripts.test_maven_build_policy",
    "scripts.test_validate_windows_release_assets",
    "scripts.test_upload_release_assets",
    "scripts.test_verify_saved_release_assets",
)

BASH_SYNTAX_FILES = (
    "scripts/create_macos_drag_dmg.sh",
    "scripts/prepare_bundled_katago.sh",
    "scripts/test_prepare_bundled_katago.sh",
    "scripts/package_macos_dmg.sh",
    "scripts/validate_macos_dmg_layout.sh",
    "scripts/package_release.sh",
    "scripts/package_windows_exe.sh",
    "scripts/run_jfr_benchmark.sh",
    "scripts/run_local_ci.sh",
    "scripts/sign_macos_release.sh",
    "scripts/sign_macos_release_with_retry.sh",
    "scripts/validate_release_assets.sh",
)


@dataclass(frozen=True)
class Step:
    name: str
    command: tuple[str, ...]
    env: dict[str, str] | None = None
    group: str = "scripts"


@dataclass
class StepResult:
    name: str
    command: list[str]
    status: str
    exit_code: int | None
    duration_seconds: float


@dataclass(frozen=True)
class JunitSummary:
    suites: int = 0
    tests: int = 0
    failures: int = 0
    errors: int = 0
    skipped: int = 0

    def plus(self, other: "JunitSummary") -> "JunitSummary":
        return JunitSummary(
            suites=self.suites + other.suites,
            tests=self.tests + other.tests,
            failures=self.failures + other.failures,
            errors=self.errors + other.errors,
            skipped=self.skipped + other.skipped,
        )


class RequiredJunitExecutionError(RuntimeError):
    def __init__(self, message: str, summary: JunitSummary):
        super().__init__(message)
        self.summary = summary


def command_display(command: Sequence[str]) -> str:
    return subprocess.list2cmdline(list(command)) if os.name == "nt" else " ".join(
        subprocess.list2cmdline([part]) for part in command
    )


def executable_from_env_or_path(env_name: str, names: Iterable[str]) -> str | None:
    configured = os.environ.get(env_name, "").strip()
    if configured:
        return configured
    for name in names:
        resolved = shutil.which(name)
        if resolved:
            return resolved
    return None


def resolve_maven() -> str:
    """Return LIZZIE_MAVEN when it is set, otherwise the repository's Maven Wrapper.

    The wrapper runs the Maven version that .mvn/wrapper/maven-wrapper.properties pins, the
    same one CI and the release builds use. A Maven on PATH is never picked up silently.
    """
    configured = os.environ.get("LIZZIE_MAVEN", "").strip()
    if configured:
        return configured
    wrapper = REPO_ROOT / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    if not wrapper.is_file():
        raise RuntimeError(
            f"The Maven Wrapper {wrapper} is missing. Restore it from git, "
            "or set LIZZIE_MAVEN to the Maven to run."
        )
    return str(wrapper)


def resolve_bash() -> str:
    configured = os.environ.get("LIZZIE_BASH", "").strip()
    if configured:
        return configured
    if os.name == "nt":
        program_files_roots = (
            os.environ.get("ProgramFiles", "C:/Program Files"),
            os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)"),
        )
        for root in program_files_roots:
            candidate = Path(root) / "Git/bin/bash.exe"
            if candidate.is_file():
                return str(candidate)
    resolved = shutil.which("bash")
    if resolved and not is_windows_wsl_bash_launcher(resolved):
        return resolved
    raise RuntimeError("bash was not found. Set LIZZIE_BASH or add Git Bash to PATH.")


def is_windows_wsl_bash_launcher(path: str, *, windows: bool | None = None) -> bool:
    if windows is None:
        windows = os.name == "nt"
    if not windows:
        return False
    normalized = path.replace("\\", "/").casefold()
    return normalized.endswith((
        "/windows/system32/bash.exe",
        "/windows/sysnative/bash.exe",
        "/microsoft/windowsapps/bash.exe",
    ))


def resolve_powershell() -> str:
    resolved = executable_from_env_or_path(
        "LIZZIE_POWERSHELL", ("pwsh", "powershell.exe", "powershell")
    )
    if not resolved:
        raise RuntimeError("PowerShell was not found.")
    return resolved


def java_major_version(maven: str) -> tuple[int, str]:
    completed = subprocess.run(
        [maven, "-version"],
        cwd=REPO_ROOT,
        check=False,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        encoding="utf-8",
        errors="replace",
    )
    output = completed.stdout.strip()
    if completed.returncode != 0:
        raise RuntimeError(f"Unable to run Maven:\n{output}")
    match = re.search(r"Java version:\s*([0-9]+)", output)
    if not match:
        raise RuntimeError(f"Unable to determine Maven Java version:\n{output}")
    return int(match.group(1)), output


def windows_steps(maven: str, powershell: str, part: str = "all") -> list[Step]:
    python = sys.executable
    temp = Path(tempfile.gettempdir()) / f"lizzieyzy-next-local-ci-{os.getpid()}"
    parser_script = (
        "$tokens=$null; $errors=$null; "
        "[System.Management.Automation.Language.Parser]::ParseFile("
        "(Resolve-Path 'scripts/windows_rtx50_analysis_benchmark.ps1'),"
        "[ref]$tokens,[ref]$errors)|Out-Null; "
        "if($errors.Count -gt 0){$errors|Format-List|Out-String|Write-Error; exit 1}"
    )
    return [
        Step("Verify repository line endings", (python, "scripts/check_line_endings.py"), group="repository"),
        Step("Verify KG-next engine and model metadata", (python, "scripts/validate_kg_metadata.py"), group="repository"),
        Step("Verify bundled JCEF logic", (python, "scripts/test_prepare_bundled_jcef.py")),
        Step("Verify ReadBoard WebView2 packaging and pipe smoke", (python, "scripts/test_readboard_packaging.py")),
        Step("Verify CPU acceptance provisioning", (python, "scripts/test_prepare_cpu_engine_acceptance.py")),
        Step("Verify acceptance runner outcomes", (python, "scripts/test_run_acceptance.py")),
        Step("Verify measured analysis evidence", (python, "scripts/test_summarize_measured_analysis.py")),
        Step(
            "Verify bundled NVIDIA runtime packaging",
            (python, "scripts/test_prepare_bundled_nvidia_runtime.py"),
        ),
        Step(
            "Parse RTX 50 benchmark PowerShell",
            (powershell, "-NoProfile", "-Command", parser_script),
        ),
        Step(
            "Verify Windows CI process supervision",
            (python, "-m", "unittest", "scripts.test_windows_ci_diagnostics"),
        ),
        Step(
            "Verify Windows product acceptance fixtures",
            (python, "-m", "unittest", "scripts.test_windows_product_acceptance"),
            env={"LIZZIE_WINDOWS_PRODUCT_TESTS_REQUIRED": "1"},
        ),
        Step(
            "Run full Windows verification gate",
            (
                maven,
                "-B",
                "-Dfmt.skip=true",
                "-Djava.awt.headless=true",
                f"-Dlizzie.work.dir={temp / 'full-tests'}",
                "-DskipTests=false",
                *java_part_arguments(part),
                "verify",
            ),
            group="java",
        ),
    ]


def portable_steps(maven: str, bash: str, part: str = "all") -> list[Step]:
    python = sys.executable
    steps = [
        Step("Test line-ending checker", (python, "scripts/test_check_line_endings.py"), group="repository"),
        Step("Verify repository line endings", (python, "scripts/check_line_endings.py"), group="repository"),
        Step("Verify KG-next engine and model metadata", (python, "scripts/validate_kg_metadata.py"), group="repository"),
        Step("Verify local Markdown links", (python, "scripts/check_markdown_links.py"), group="repository"),
        # These tests consume repository prose and must also run on documentation-only PRs.
        Step(
            "Test KG-next metadata and documentation",
            (python, "scripts/test_validate_kg_metadata.py"), group="repository",
        ),
        Step(
            "Verify Windows download guidance",
            (python, "-m", "unittest", "scripts.test_windows_download_guidance"), group="repository",
        ),
        Step(
            "Verify release workflow and checklist identity",
            (python, "-m", "unittest", "scripts.test_validate_release_workflow_identity"), group="repository",
        ),
        Step(
            "Verify macOS signing and documentation",
            (python, "-m", "unittest", "scripts.test_macos_signing_security"), group="repository",
        ),
        Step(
            "Verify CI and release workflow contracts",
            (python, "-m", "unittest", "scripts.test_workflow_contracts"), group="repository",
        ),
        Step("Compile release helper Python", (python, "-m", "py_compile", *PY_COMPILE_FILES)),
    ]
    steps.extend(
        Step(f"Run {Path(script).name}", (python, script)) for script in DIRECT_PYTHON_TESTS
    )
    steps.append(
        Step(
            "Verify bundled KataGo shell logic",
            bash_login_command(bash, "scripts/test_prepare_bundled_katago.sh"),
            env={"PYTHON_BIN": python},
        )
    )
    # These controlled process fixtures require Linux; they do not replace native product acceptance.
    modules = UNITTEST_MODULES
    if sys.platform.startswith("linux"):
        if platform.machine().lower() in {"amd64", "x86_64"}:
            modules += ("scripts.test_linux_product_acceptance",)
        modules += ("scripts.test_macos_product_acceptance",)
    steps.extend(
        Step(
            f"Run {module}",
            (python, "-m", "unittest", module),
            env={"LIZZIE_BASH": bash, "LIZZIE_PYTHON": python},
        )
        for module in modules
    )
    steps.extend(
        Step(
            f"Parse {script}",
            bash_login_command(bash, "bash", "-n", script),
        )
        for script in BASH_SYNTAX_FILES
    )
    steps.append(
        Step(
            "Run full portable verification gate",
            (
                maven,
                "-B",
                "-Dfmt.skip=true",
                "-Djava.awt.headless=true",
                "-DskipTests=false",
                *java_part_arguments(part),
                "verify",
            ),
            group="java",
        )
    )
    return steps


def bash_login_command(bash: str, *command: str) -> tuple[str, ...]:
    # Git Bash only adds its usr/bin tools for a login shell when launched
    # programmatically from a regular Windows process.
    return (bash, "-lc", shlex.join(command))


def deduplicate_steps(steps: Iterable[Step]) -> list[Step]:
    result: list[Step] = []
    seen: set[tuple[str, ...]] = set()
    for step in steps:
        if step.command in seen:
            continue
        seen.add(step.command)
        result.append(step)
    return result


def build_steps(
    profile: str, maven: str, bash: str | None, powershell: str | None,
    group: str = "all", part: str = "all",
) -> list[Step]:
    if group == "tensorrt-ui":
        if profile != "windows":
            raise RuntimeError("The tensorrt-ui group requires --profile windows.")
        evidence_dir = REPO_ROOT / "target" / "tensorrt-ui" / "probes"
        reports_dir = REPO_ROOT / "target" / "tensorrt-ui" / "surefire-reports"
        maven_log = REPO_ROOT / "target" / "tensorrt-ui" / "maven.log"
        return [
            Step(
                "Run TensorRT UI acceptance",
                (
                    maven,
                    "-B",
                    "--log-file",
                    str(maven_log),
                    "-Dfmt.skip=true",
                    "-Djacoco.skip=true",
                    "-Djava.awt.headless=false",
                    "-Dlizzie.desktop.required=true",
                    f"-Dlizzie.desktop.evidence.dir={evidence_dir}",
                    f"-Dsurefire.reportsDirectory={reports_dir}",
                    f"-Dtest={surefire_test_selection(TENSORRT_UI_TESTS)}",
                    "test",
                ),
                group="tensorrt-ui",
            )
        ]

    if group in {"desktop", "desktop-races"}:
        report_root = REPO_ROOT / "target" / "desktop-smoke"
        selections = desktop_part_tests(part)
        if group == "desktop-races":
            report_root /= "races"
            selections = DESKTOP_RACE_TESTS
        evidence_dir = report_root / "probes"
        reports_dir = report_root / "surefire-reports"
        return [
            Step(
                "Run desktop race tests" if group == "desktop-races" else "Run desktop smoke tests",
                (
                    maven,
                    "-B",
                    "-Dfmt.skip=true",
                    "-Djacoco.skip=true",
                    "-Djava.awt.headless=false",
                    "-Dlizzie.desktop.required=true",
                    f"-Dlizzie.desktop.evidence.dir={evidence_dir}",
                    f"-Dsurefire.reportsDirectory={reports_dir}",
                    f"-Dtest={surefire_test_selection(selections)}",
                    "test",
                ),
                group=group,
            )
        ]
    if group in {"engine-process", "native-clipboard"}:
        native_clipboard = group == "native-clipboard"
        report_root = REPO_ROOT / "target" / (
            "native-clipboard" if native_clipboard else "engine-process-smoke"
        )
        selections = NATIVE_CLIPBOARD_TESTS if native_clipboard else ENGINE_PROCESS_TESTS
        evidence_dir = report_root / "probes"
        reports_dir = report_root / "surefire-reports"
        return [
            Step(
                "Run native macOS clipboard tests" if native_clipboard else "Run engine process tests",
                (
                    maven,
                    "-B",
                    "-Dfmt.skip=true",
                    "-Djacoco.skip=true",
                    "-Djava.awt.headless=false",
                    "-Dlizzie.desktop.required=true",
                    f"-Dlizzie.desktop.evidence.dir={evidence_dir}",
                    f"-Dsurefire.reportsDirectory={reports_dir}",
                    f"-Dtest={surefire_test_selection(selections)}",
                    "test",
                ),
                group=group,
            )
        ]
    if group in {"all", "scripts"}:
        if profile in {"portable", "all"} and bash is None:
            raise RuntimeError("The selected scripts require bash.")
        if profile in {"windows", "all"} and powershell is None:
            raise RuntimeError("The selected scripts require PowerShell.")
    if profile == "windows":
        steps = windows_steps(maven, powershell or "pwsh", part)
    elif profile == "portable":
        steps = portable_steps(maven, bash or "bash", part)
    else:
        steps = windows_steps(maven, powershell or "pwsh", part) + portable_steps(maven, bash or "bash", part)
        # A local Windows run cannot become an Ubuntu run by invoking Maven twice.
        steps = [step for step in steps if step.name != "Run full portable verification gate"]
        steps = deduplicate_steps(steps)
    return [step for step in steps if group == "all" or step.group == group]


def git_output(*args: str) -> str:
    completed = subprocess.run(
        ["git", *args],
        cwd=REPO_ROOT,
        check=True,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        encoding="utf-8",
        errors="replace",
    )
    return completed.stdout.strip()


def require_clean_checkout() -> None:
    status = git_output("status", "--porcelain", "--untracked-files=all")
    if status:
        raise RuntimeError(f"Checkout is dirty:\n{status}")


def parse_suite(element: ET.Element) -> JunitSummary:
    if element.tag.endswith("testsuites"):
        total = JunitSummary()
        for child in element:
            if child.tag.endswith("testsuite"):
                total = total.plus(parse_suite(child))
        return total
    return JunitSummary(
        suites=1,
        tests=int(element.attrib.get("tests", "0")),
        failures=int(element.attrib.get("failures", "0")),
        errors=int(element.attrib.get("errors", "0")),
        skipped=int(element.attrib.get("skipped", "0")),
    )


def collect_junit_summary(
    root: Path = REPO_ROOT / "target",
    required_tests: Sequence[tuple[str, str]] = (),
) -> JunitSummary:
    summary = JunitSummary()
    missing = set(required_tests)
    required_classes = {classname for classname, _ in required_tests}
    unsuccessful: list[str] = []
    files: list[Path] = []
    for directory in (root / "surefire-reports", root / "failsafe-reports"):
        if directory.is_dir():
            files.extend(sorted(directory.glob("TEST-*.xml")))
    for path in files:
        try:
            report = ET.parse(path).getroot()
            summary = summary.plus(parse_suite(report))
            for case in report.iter("testcase"):
                classname = case.attrib.get("classname", "")
                name = case.attrib.get("name", "")
                failed = any(case.find(status) is not None for status in ("failure", "error"))
                if failed:
                    unsuccessful.append(f"{classname}.{name}")
                if classname not in required_classes:
                    continue
                if case.find("skipped") is not None:
                    unsuccessful.append(f"{classname}.{name}")
                elif not failed:
                    missing.discard((classname, name))
        except (ET.ParseError, OSError, ValueError) as error:
            raise RuntimeError(f"Unable to parse JUnit report {path}: {error}") from error
    if missing or unsuccessful or summary.failures or summary.errors:
        details = []
        if missing:
            details.append("missing successful cases: " + ", ".join(f"{c}.{n}" for c, n in sorted(missing)))
        if unsuccessful:
            details.append("unsuccessful cases: " + ", ".join(unsuccessful))
        if summary.failures or summary.errors:
            details.append(f"JUnit reports contain {summary.failures} failures and {summary.errors} errors")
        raise RequiredJunitExecutionError(
            "Required JUnit execution not satisfied: " + "; ".join(details), summary
        )
    return summary


def reset_junit_reports(root: Path = REPO_ROOT / "target") -> None:
    for directory in (root / "surefire-reports", root / "failsafe-reports"):
        if directory.exists():
            shutil.rmtree(directory)




def overall_result(success: bool, results: Sequence[StepResult]) -> str:
    if success and all(result.status in {"passed", "planned"} for result in results):
        return "PASS"
    return "FAIL"


def write_summary(
    output_dir: Path,
    profile: str,
    dry_run: bool,
    started_at: str,
    duration_seconds: float,
    java_details: str,
    results: list[StepResult],
    junit: JunitSummary,
    success: bool,
    group: str,
    junit_executed: bool,
    part: str = "all",
) -> None:
    output_dir.mkdir(parents=True, exist_ok=True)
    status = overall_result(success, results)
    payload = {
        "schema_version": 1,
        "result": status,
        "profile": profile,
        "group": group,
        "part": part,
        "dry_run": dry_run,
        "started_at": started_at,
        "duration_seconds": round(duration_seconds, 3),
        "platform": platform.platform(),
        "python": sys.version.split()[0],
        "java": java_details,
        "git_sha": git_output("rev-parse", "HEAD"),
        "junit": asdict(junit),
        "junit_status": "collected" if junit_executed else "not executed",
        "steps": [asdict(result) for result in results],
    }
    (output_dir / "local-ci-summary.json").write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    lines = [
        "# Local CI summary",
        "",
        f"- Result: **{status}**",
        f"- Profile: `{profile}`",
        f"- Group: `{group}`",
        f"- Part: `{part}`",
        f"- Java: {java_details}",
        f"- Git SHA: `{payload['git_sha']}`",
        f"- Duration: `{duration_seconds:.1f}s`",
        (
            "- JUnit: "
            f"{junit.tests} tests, {junit.failures} failures, "
            f"{junit.errors} errors, {junit.skipped} skipped"
            if junit_executed else "- JUnit: not executed"
        ),
        "",
        "| Step | Result | Seconds |",
        "| --- | --- | ---: |",
    ]
    lines.extend(
        f"| {result.name.replace('|', '/')} | {result.status} | {result.duration_seconds:.1f} |"
        for result in results
    )
    (output_dir / "local-ci-summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def run(args: argparse.Namespace) -> int:
    started_clock = time.monotonic()
    started_at = datetime.now(timezone.utc).isoformat()
    output_dir = (REPO_ROOT / args.summary_dir).resolve()
    results: list[StepResult] = []
    java_selected = args.group in {"all", "java"}
    desktop_selected = args.group in {"desktop", "desktop-races"}
    desktop_root = REPO_ROOT / "target" / "desktop-smoke"
    if args.group == "desktop-races":
        desktop_root /= "races"
    engine_process_selected = args.group == "engine-process"
    tensorrt_ui_selected = args.group == "tensorrt-ui"
    native_clipboard_selected = args.group == "native-clipboard"
    display_selected = (
        desktop_selected or engine_process_selected or tensorrt_ui_selected or native_clipboard_selected
    )
    scripts_selected = args.group in {"all", "scripts"}
    needs_java = java_selected or display_selected
    java_details = "not executed"
    junit_executed = False

    try:
        if args.require_clean:
            require_clean_checkout()
        if tensorrt_ui_selected and args.profile != "windows":
            raise RuntimeError("The tensorrt-ui group requires --profile windows.")
        if native_clipboard_selected and not args.dry_run and sys.platform != "darwin":
            raise RuntimeError("Native clipboard CI requires an actual macOS host.")
        if display_selected and not args.dry_run:
            if sys.platform.startswith("linux") and not os.environ.get("DISPLAY", "").strip():
                raise RuntimeError(
                    "Display CI requires DISPLAY on Linux. Start Xvfb or set DISPLAY."
                )
        if java_selected and not args.dry_run:
            reset_junit_reports()
            junit_executed = True
        elif tensorrt_ui_selected and not args.dry_run:
            tensorrt_root = REPO_ROOT / "target" / "tensorrt-ui"
            if tensorrt_root.exists():
                shutil.rmtree(tensorrt_root)
            tensorrt_root.mkdir(parents=True, exist_ok=True)
            junit_executed = True
        elif display_selected and not args.dry_run:
            if desktop_selected:
                report_root = desktop_root
            else:
                report_root = REPO_ROOT / "target" / (
                    "native-clipboard" if native_clipboard_selected else "engine-process-smoke"
                )
            reset_junit_reports(report_root)
            junit_executed = True
        maven = (args.maven or resolve_maven()) if needs_java else "mvn"
        bash = None
        powershell = None
        if scripts_selected and args.profile in {"portable", "all"}:
            bash = args.bash or ("bash" if args.dry_run else resolve_bash())
        if scripts_selected and args.profile in {"windows", "all"}:
            powershell = args.powershell or (
                "pwsh" if args.dry_run else resolve_powershell()
            )
        if needs_java and not args.dry_run:
            major, java_details = java_major_version(maven)
            if major != 21:
                raise RuntimeError(
                    f"Local CI requires JDK 21, but Maven is using Java {major}. "
                    "Set JAVA_HOME to a JDK 21 installation."
                )
        steps = build_steps(args.profile, maven, bash, powershell, args.group, args.part)
        steps.append(Step("Verify working-tree diff", ("git", "diff", "--check")))

        for index, step in enumerate(steps, start=1):
            print(f"[{index}/{len(steps)}] {step.name}", flush=True)
            print(f"  {command_display(step.command)}", flush=True)
            if args.dry_run:
                results.append(
                    StepResult(step.name, list(step.command), "planned", None, 0.0)
                )
                continue
            step_started = time.monotonic()
            completed = subprocess.run(
                step.command,
                cwd=REPO_ROOT,
                env={
                    **os.environ,
                    "PYTHONIOENCODING": "utf-8",
                    "PYTHONUTF8": "1",
                    **(step.env or {}),
                },
                check=False,
            )
            elapsed = time.monotonic() - step_started
            status = "passed" if completed.returncode == 0 else "failed"
            results.append(
                StepResult(
                    step.name,
                    list(step.command),
                    status,
                    completed.returncode,
                    round(elapsed, 3),
                )
            )
            if completed.returncode != 0:
                raise RuntimeError(
                    f"Step failed with exit code {completed.returncode}: {step.name}"
                )
        if tensorrt_ui_selected and not args.dry_run:
            maven_log = REPO_ROOT / "target" / "tensorrt-ui" / "maven.log"
            if not maven_log.is_file() or maven_log.stat().st_size == 0:
                raise RuntimeError(
                    f"TensorRT UI acceptance did not preserve Maven output: {maven_log}"
                )
        if args.require_clean:
            require_clean_checkout()
        return_code = 0
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(f"Local CI failed: {error}", file=sys.stderr, flush=True)
        return_code = 1

    junit = JunitSummary()
    try:
        if junit_executed:
            if desktop_selected:
                required_tests = (
                    DESKTOP_RACE_REQUIRED_TESTS if args.group == "desktop-races"
                    else required_test_cases(desktop_part_tests(args.part))
                )
                report_root = desktop_root
            elif engine_process_selected:
                required_tests = ENGINE_PROCESS_REQUIRED_TESTS
                report_root = REPO_ROOT / "target" / "engine-process-smoke"
            elif tensorrt_ui_selected:
                required_tests = TENSORRT_UI_REQUIRED_TESTS
                report_root = REPO_ROOT / "target" / "tensorrt-ui"
            elif native_clipboard_selected:
                required_tests = NATIVE_CLIPBOARD_REQUIRED_TESTS
                report_root = REPO_ROOT / "target" / "native-clipboard"
            else:
                required_tests = JAVA_REQUIRED_TESTS
                if sys.platform == "win32":
                    required_tests += WINDOWS_JAVA_REQUIRED_TESTS
                if args.part != "all":
                    required_tests = tuple(case for case in required_tests if args.part in java_parts(case[0]))
                report_root = None
            if report_root is None:
                junit = collect_junit_summary(required_tests=required_tests)
            else:
                junit = collect_junit_summary(report_root, required_tests=required_tests)
            if java_selected and args.part != "all":
                require_java_part_reports(args.part, REPO_ROOT / "target", REPO_ROOT / "src" / "test" / "java")
    except (OSError, RuntimeError) as error:
        if isinstance(error, RequiredJunitExecutionError):
            junit = error.summary
        print(f"Local CI failed: {error}", file=sys.stderr, flush=True)
        return_code = 1

    try:
        write_summary(
            output_dir,
            args.profile,
            args.dry_run,
            started_at,
            time.monotonic() - started_clock,
            java_details,
            results,
            junit,
            return_code == 0,
            args.group,
            junit_executed,
            args.part,
        )
        print(f"Local CI report: {output_dir}", flush=True)
        print(
            "JUnit: "
            f"{junit.tests} tests, {junit.failures} failures, "
            f"{junit.errors} errors, {junit.skipped} skipped" if junit_executed else "JUnit: not executed",
            flush=True,
        )
    except (OSError, RuntimeError) as error:
        print(f"Unable to write local CI report: {error}", file=sys.stderr, flush=True)
        return 1
    return return_code


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--profile", choices=("windows", "portable", "all"), default="all"
    )
    parser.add_argument(
        "--group",
        choices=(
            "all", "repository", "scripts", "java", "desktop", "desktop-races", "engine-process",
            "tensorrt-ui", "native-clipboard"
        ),
        default="all",
    )
    parser.add_argument(
        "--part",
        choices=("all", *dict.fromkeys(part for parts in GROUP_PARTS.values() for part in parts)),
        default="all",
        help="run one CI job's part of the java (engine, lifecycle-1, lifecycle-2, rest) or desktop (races, rest) group",
    )
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--require-clean", action="store_true")
    parser.add_argument("--summary-dir", default="target/local-ci")
    parser.add_argument("--maven")
    parser.add_argument("--bash")
    parser.add_argument("--powershell")
    args = parser.parse_args(argv)
    if args.part != "all" and args.part not in GROUP_PARTS.get(args.group, ()):
        parser.error(f"--part {args.part} does not belong to --group {args.group}")
    return args


if __name__ == "__main__":
    raise SystemExit(run(parse_args()))
