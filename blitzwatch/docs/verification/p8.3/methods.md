# P8.3 最终设备逐项结果

[复测说明](README.md) · 候选 `5b44af4` · WatchP61，API 34，飞行模式。185 个唯一方法，192 次具名完成。表内每个组均返回完成码 0。

## com.blitz.downloader.activity.TagFrequencySettingsTest

| 方法 | 通过组 |
| --- | --- |
| `rootsShowPersistedSwitchAndChildrenInherit` | 下载器日间、下载器夜间 |

## com.blitz.downloader.activity.VideoPlayerInteractionTest

| 方法 | 通过组 |
| --- | --- |
| `firstTapShowsTitle_secondTapPauses_nextTapResumes` | 下载器日间、下载器夜间 |
| `rapidTapsPause_andPauseSurvivesBackgroundAndRecreation` | 下载器日间、下载器夜间 |
| `swipeWhilePausedStartsNextVideo_andRecreationKeepsCurrentItem` | 下载器日间、下载器夜间 |

## com.blitz.downloader.cloud.CloudConnectionTest

| 方法 | 通过组 |
| --- | --- |
| `successfulTestPersistsOnlyCredentialsAndRefillsAfterReopen` | 下载器日间 |

## com.blitz.downloader.cloud.CloudPanelTest

| 方法 | 通过组 |
| --- | --- |
| `disabledBeforeConfirmation` | 下载器日间 |
| `singleBackupActionTracksQueue` | 下载器日间 |

## com.blitz.downloader.cloud.PairingDeviceTest

| 方法 | 通过组 |
| --- | --- |
| `sendOverLoopback` | 发送 |

## com.blitz.downloader.cloud.PairingScreenTest

| 方法 | 通过组 |
| --- | --- |
| `entranceAndReturn` | 下载器日间 |
| `oversizedFormClearsPasswordAndCanCorrectInSameSession` | 下载器日间 |
| `permissionBeforeResumeDenialAndLateResults` | 下载器日间 |
| `syntheticFormKeyboardAndMask` | 下载器日间 |

## com.blitz.downloader.data.DatabaseBackupTest

| 方法 | 通过组 |
| --- | --- |
| `completeRoomSnapshotPreservesWalTypesSchemaSequenceAndIdentity` | 下载器日间 |
| `fileAndAuthorizedStreamRestoreUseValidatedSingleFile` | 下载器日间 |
| `interruptedAndCorruptCopiesDoNotPublishOrLoseRecoveryPoints` | 下载器日间 |
| `largeMetadataAndConcurrentWriterKeepTransactionView` | 下载器日间 |
| `legacyWalIsValidatedInIsolationAndUnknownLinksNeverDeleted` | 下载器日间 |

## com.blitzfeng.blitzwatch.CachePlaybackTest

| 方法 | 通过组 |
| --- | --- |
| `automaticReplacementInvalidatesSelectionAndOpenConfirmation` | 东看看常规 |
| `countChangesAndNewItemsKeepActiveQueue` | 东看看常规 |
| `disabledDoesNotWriteOrPreload` | 东看看常规 |
| `filteredPlaylistDeletionPreservesOriginalAndOfflineBytes` | 东看看常规 |
| `fitAndCrop16by9` | 东看看常规 |
| `fitAndCrop21by9` | 东看看常规 |
| `independentStorageFailuresAndRetry` | 东看看常规 |
| `interruptedPointRemovedCandidateAndRetry` | 东看看常规 |
| `interruptedThenIndependentNext` | 东看看常规 |
| `isolationDropsOfflineDrafts` | 东看看常规 |
| `lateStorageWritesAcrossBothEntrances` | 东看看常规 |
| `lazyOfflineProbeAndCancel` | 东看看常规 |
| `loopWithoutCandidatesAndMobileNotice` | 东看看常规 |
| `managementScreens` | 东看看常规 |
| `narrowOfflineAnchorAndNewVersion` | 东看看常规 |
| `offlineCandidatesAndRecovery` | 东看看常规 |
| `offlineGrid10000` | 东看看常规 |
| `offlineGrid3000` | 东看看常规 |
| `offlineGrid5000` | 东看看常规 |
| `offlineLayoutsAndCarEditor` | 东看看常规 |
| `offlineManagementPlaybackAndRelease` | 东看看常规 |
| `oldReaderFailedUpdateThenSwapAndCorruption` | 东看看常规 |
| `p5RemovedWithCacheCopyAndOnlineExhaustion` | 东看看常规 |
| `pauseClearContinueCancel` | 东看看常规 |
| `playlistOutageKeepsMediaAndReplaysEdit` | 列表回环 |
| `prefetch24` | 东看看常规 |
| `prefetch8` | 东看看常规 |
| `realCopyAfterClearAndOfflinePlayback` | 东看看常规 |
| `realMixedQueueAndExplicitFallback` | 东看看常规 |
| `removedCopyAndPlaylistPoint` | 东看看常规 |
| `sameVersionCopyResumesAtGap` | 东看看常规 |
| `secondPassAtEightSecondsSurvivesPlaylistAndCountChange` | 东看看常规 |
| `shuffledMixedRound` | 东看看常规 |
| `sparseDownloadsAndBufferPressure` | 东看看常规 |
| `stopSlowNextOnBackgroundSeekClearOrScopeChange` | 东看看常规 |
| `storageBothLayouts` | 东看看常规 |
| `threePassesOfflineReopenClearAndRetry` | 东看看常规 |
| `throttledHandoffAndCancellation` | 东看看常规 |

## com.blitzfeng.blitzwatch.ConnectionScreenTest

| 方法 | 通过组 |
| --- | --- |
| `bothThemesAndWindowsAllowScrollingToEveryFieldAndAction` | 东看看常规 |
| `cancelPairedSwitchPreservesEncryptedConnection` | 东看看常规 |
| `manualLoginSelectionSaveRestartExpiredSessionAndSwitch` | 手动、东看看常规 |
| `missingPairedTargetNeverSelectsOtherPublication` | 东看看常规 |
| `navigateFromBothEntrancesAndKeepDraftOnlyDuringRecreation` | 东看看常规 |
| `twoProcessesPairOverLoopback` | 接收 |

## com.blitzfeng.blitzwatch.CoverLoaderTest

| 方法 | 通过组 |
| --- | --- |
| `corruptCancelAndEvict` | 东看看常规 |
| `dedupOfflineChangedIsolationAndSampling` | 东看看常规 |

## com.blitzfeng.blitzwatch.HomeWindowTest

| 方法 | 通过组 |
| --- | --- |
| `offlineWindowsAtThreeScales` | 东看看常规 |
| `tiesMissingDatesRemovalAndRevisionIsolation` | 东看看常规 |

## com.blitzfeng.blitzwatch.KeystoreConnectionTest

| 方法 | 通过组 |
| --- | --- |
| `authenticatedRestoreRandomIvNoPlaintextAndFailedWritePreservesOldRecord` | 东看看常规 |

## com.blitzfeng.blitzwatch.LibraryScreenTest

| 方法 | 通过组 |
| --- | --- |
| `correctRejectedRestoreFromSettings` | 东看看常规 |
| `customCountAndKeyboard` | 东看看常规 |
| `dualLayoutsDayNightLargeTextAndReturn` | 东看看常规 |
| `failuresKeepSnapshotAndNoticeOnlyOnceOnHome` | 东看看常规 |
| `isolationAndLateScopeOnBothPages` | 东看看常规 |
| `manualBothRoutesAndBack` | 东看看常规 |
| `readFailureBlocksOnlyPersistentOrderAndRetryRestoresIt` | 东看看常规 |
| `restartWithFailureUsesInlineStatusAndReadRetry` | 东看看常规 |
| `syncLayoutsConflictAndReturn` | 东看看常规 |

## com.blitzfeng.blitzwatch.LibraryWorkflowTest

| 方法 | 通过组 |
| --- | --- |
| `cancellationInsideTransactionRollsBackRowsAndRevision` | 东看看常规 |
| `queuedQueriesCannotReturnAfterSwitchingAwayAndBack` | 东看看常规 |
| `upgradeRetryCoalescingOfflineAndLateResponse` | 东看看常规 |

## com.blitzfeng.blitzwatch.OfflineManagementTest

| 方法 | 通过组 |
| --- | --- |
| `localAgeRemovalAndVersionGuard` | 东看看常规 |
| `offlineRoundReopensAndAnotherLibraryCannotAffectAge` | 东看看常规 |
| `statusesAutomaticAndQuotaAtStartup` | 东看看常规 |
| `tenThousandAndStaleSelections` | 东看看常规 |

## com.blitzfeng.blitzwatch.OfflineRepositoryTest

| 方法 | 通过组 |
| --- | --- |
| `membershipsReopenPauseAndExclusion` | 东看看常规 |

## com.blitzfeng.blitzwatch.PairingScreenTest

| 方法 | 通过组 |
| --- | --- |
| `inactiveQrAcrossSizes` | 东看看常规 |
| `offlineRefreshManualAndBack` | 东看看常规 |
| `refreshAndPauseInvalidateTheDisplayedSession` | 东看看常规 |

## com.blitzfeng.blitzwatch.PlaybackTest

| 方法 | 通过组 |
| --- | --- |
| `automaticDraftCancelSaveAndPending` | 东看看常规 |
| `carAndPhoneCountEditorAndManualChanges` | 东看看常规 |
| `changedContentDoesNotUseOldPosition` | 东看看常规 |
| `coldDeniedFocusDoesNotRecordAnotherView` | 东看看常规 |
| `coldEndedDoesNotAutoplay` | 东看看常规 |
| `coldPausedKeepsManualPause` | 东看看常规 |
| `coldPlayingOnlyOnceAndPassiveBackground` | 东看看常规 |
| `coldWithoutPointStaysHome` | 东看看常规 |
| `deniedFocusAndFailedNextKeepPlayableLastFrame` | 东看看常规 |
| `directControllerUsesQueueFromSecondHalfAndNeverReplacesIt` | 东看看常规 |
| `expiryRetriesAndDisconnectedManualRecovery` | 东看看常规 |
| `filteredNaturalPlaybackControlsAndReturn` | 东看看常规 |
| `filteredSecondItemResumesBeforeOpeningQueue` | 东看看常规 |
| `focusSignalsRespectManualPauseSwitchAndStaleGain` | 东看看常规 |
| `foregroundAndPausedReturns` | 东看看常规 |
| `foregroundWindowAndGlobalDispatch` | 东看看常规 |
| `immediateExitAndMissingDetails` | 东看看常规 |
| `isolationClosesManagementDraft` | 东看看常规 |
| `loginExpiryAndSkipWhenAvailable` | 东看看常规 |
| `loopWrapUsesSameControllerCommandsAndKeepsPause` | 东看看常规 |
| `modeGeometryThemeAndPreference` | 东看看常规 |
| `naturalShortClipsShareOneInactivityTimer` | 东看看常规 |
| `nonzeroSecondPassFailureAndBackgroundDuringBackoff` | 东看看常规 |
| `p5LayoutsAndFilteredCreation` | 东看看常规 |
| `p5ManageAndOrder` | 东看看常规 |
| `p5QuickChangeAfterCutAndRecycle` | 东看看常规 |
| `p5ResumeAndFilteredSources` | 东看看常规 |
| `pausedPreviewHighlightsOnlyThisReturn` | 东看看常规 |
| `previewCommitCancelAndLock` | 东看看常规 |
| `queueDetailsBothLayoutsAndHistoryClearing` | 东看看常规 |
| `queueLoadReplacementBackgroundAndScopeChange` | 东看看常规 |
| `randomResumeAcrossProcesses` | 跨进程写入、跨进程重开、东看看常规 |
| `rawMediaButtonsAndDisabledOrBackgroundSessions` | 东看看常规 |
| `refreshThenSwitchOutsideAuthorKeepsGridOffset` | 东看看常规 |
| `staleLoadsAndTagOnlyRefresh` | 东看看常规 |
| `staleSeekAfterLoopReplacementAndBackground` | 东看看常规 |
| `tapDelayHideAndSheet` | 东看看常规 |
| `watchedQueriesAfterRealFrame` | 东看看常规 |

## com.blitzfeng.blitzwatch.PlaylistSyncTest

| 方法 | 通过组 |
| --- | --- |
| `automaticSourcesAfterMissedCycle` | 列表回环 |
| `badBaseAndMismatchedReceiptStayBlocked` | 列表回环 |
| `bothOrdersConverge` | 列表回环 |
| `collisionAndOldRelation` | 列表回环 |
| `concurrentEditFrozenAndPurged` | 列表回环 |
| `coordinatorCoalescesAndRetainsFailure` | 列表回环 |
| `earlierBackupKeepsPendingAndLocalState` | 列表回环 |
| `failureReplayRecoveryAndIsolation` | 列表回环 |
| `lateLocalDeleteKeepsExplicitChoicesButRemoteCycleResets` | 列表回环 |
| `offlineChainPageRollbackAndLargeList` | 列表回环 |
| `realRebindRejectsOfflineDraftAndRestoresOriginalSources` | 列表回环 |
| `restoreNameCorrectionReplaysSameListAndKeepsTail` | 列表回环 |
| `staleRestoreCorrectionCannotCrossDeletionCycle` | 列表回环 |

## com.blitzfeng.blitzwatch.PlaylistTest

| 方法 | 通过组 |
| --- | --- |
| `actualRoundsFilteredPlaybackRemovalAndClear` | 东看看常规 |
| `completeResultsTransactionsIsolationAndReplay` | 东看看常规 |
| `invalidOnlyAfterCommitAndCleanupRechecksRelation` | 东看看常规 |
| `offlineAllowedButExpiredAndStaleSessionBlocked` | 东看看常规 |
| `pageValidationIsAtomicAndRollbackNeedsReview` | 东看看常规 |
| `quickReceiptsRecycleAndLaterRelationships` | 东看看常规 |

## com.blitzfeng.blitzwatch.ProbeNavigationTest

| 方法 | 通过组 |
| --- | --- |
| `explicitPortraitCanBeReleasedAndDisabledSteeringPersists` | 东看看常规 |
| `longPressRendersAndRetainsPausedItemAcrossRecreationThenExitsToEmptyHome` | 东看看常规 |

## com.blitzfeng.blitzwatch.ProbePlaybackTest

| 方法 | 通过组 |
| --- | --- |
| `closedDisabledAndEmptySessionsRejectStaleCommands` | 东看看常规 |
| `competingAudioFocusPausesAndStopsExternalControl` | 东看看常规 |
| `controllerWithoutKeySkipsFromSecondHalfAndCannotReplaceQueue` | 东看看常规 |
| `foregroundOnlyAndManualPauseSurvivesBackground` | 东看看常规 |
| `preparingAndErrorsNeverReportFalseSuccess` | 东看看常规 |
| `rawButtonRepeatsAndRapidPressesUseOnlyOneCommandPerCycle` | 东看看常规 |
| `windowOnlyObservesTargetKeysAndHistoryIsEphemeral` | 东看看常规 |

## com.blitzfeng.blitzwatch.SegmentCacheTest

| 方法 | 通过组 |
| --- | --- |
| `badRangesTruncationAndReclaimedFile` | 东看看常规 |
| `cancelDuringBlockedResponseReleasesGate` | 东看看常规 |
| `continuousPrefixThenOfflineHoleAndWriteFailure` | 东看看常规 |
| `quotaBoundariesAndDeferredEviction` | 东看看常规 |
| `seekHolesReopenAndAuthorization` | 东看看常规 |

## com.blitzfeng.blitzwatch.VideoHomeTest

| 方法 | 通过组 |
| --- | --- |
| `carFiltersAndWindows` | 东看看常规 |
| `changingLayoutOrScopeCannotSubmitOldDraft` | 东看看常规 |
| `coldStartOrder` | 东看看常规 |
| `dayNightSizesAndLastRow` | 东看看常规 |
| `deepOffsetDoesNotHideAnchorOnNarrowerCards` | 东看看常规 |
| `filteredNonZeroAnchorAndStaleDraftOnRefresh` | 东看看常规 |
| `missingAndLongFieldsRetainTheirOwnLines` | 东看看常规 |
| `narrowCarLargeCountAndLibraryStates` | 东看看常规 |
| `phoneDraftSearchCancelAndNoMatches` | 东看看常规 |
| `pullRefreshFailureAndAnchorAcrossColumnsAndSettings` | 东看看常规 |
| `savedGridRestoresNonZeroOffset` | 东看看常规 |

## com.blitzfeng.blitzwatch.VideoQueryTest

| 方法 | 通过组 |
| --- | --- |
| `migratePopulatedV1AndReopenWithoutLosingCatalog` | 东看看常规 |
| `migratePopulatedV2AndKeepWatched` | 东看看常规 |
| `migratePopulatedV3AndKeepRound` | 东看看常规 |
| `migratePopulatedV4AndKeepPending` | 东看看常规 |
| `migratePopulatedV5AndKeepOffline` | 东看看常规 |
| `migratePopulatedV6AndKeepAll` | 东看看常规 |
| `offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales` | 东看看常规 |
| `stableKeysIntersectionAndLiteralSearch` | 东看看常规 |
| `watchedBelongsOnlyToThisDeviceSiteAccountAndLibrary` | 东看看常规 |

## com.blitzfeng.blitzwatch.ViewingTest

| 方法 | 通过组 |
| --- | --- |
| `largeRoundReopenRollbackAndClear` | 东看看常规 |

## com.blitzfeng.blitzwatch.WatchDatabaseTest

| 方法 | 通过组 |
| --- | --- |
| `auditActualWritesRepairAndSoftRemoval` | 东看看常规 |
| `measureFullImportReopenAndPages` | 东看看常规 |
| `scopesLabelsUnknownDatesAndOrdering` | 东看看常规 |
| `stalePlanAndMidTransactionFailureLeaveLastCompleteSnapshot` | 东看看常规 |

## com.blitzfeng.blitzwatch.WatchShellTest

| 方法 | 通过组 |
| --- | --- |
| `realPreferencesSurviveRecreationAndBothBackActions` | 东看看常规 |
| `rotationAndLargeTextKeepSettingsReachableInNarrowCarPreview` | 东看看常规 |
| `switchUsesOneToggleTargetAndHonorsDisabledState` | 东看看常规 |
