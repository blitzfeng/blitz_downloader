# 首轮设备逐项结果

保留 `bd6910f` 首轮的 179 项。此后兼容修复和六项定向复测的逐项结果见[验证记录](verification.md)第 5 节。

按完整类名与方法名去重。括号内依次列运行组和 AndroidJUnitRunner 完成码，0 通过，负数按实际失败或跳过处理。无类名或方法名的量测不计入。分组与执行条件见[验证记录](verification.md)。

## com.blitz.downloader.activity.TagFrequencySettingsTest（1）

- `rootsShowPersistedSwitchAndChildrenInherit`（theme-no -2，theme-yes -2，night2 -2，day2 -2）

## com.blitz.downloader.activity.VideoPlayerInteractionTest（3）

- `firstTapShowsTitle_secondTapPauses_nextTapResumes`（compat 0，playerall 0）
- `rapidTapsPause_andPauseSurvivesBackgroundAndRecreation`（compat -2，player1 -2，player2 -2，player3 -2，playerall -2）
- `swipeWhilePausedStartsNextVideo_andRecreationKeepsCurrentItem`（compat 0，playerall 0）

## com.blitz.downloader.cloud.CloudConnectionTest（1）

- `successfulTestPersistsOnlyCredentialsAndRefillsAfterReopen`（compat 0）

## com.blitz.downloader.cloud.CloudPanelTest（2）

- `disabledBeforeConfirmation`（compat 0）
- `singleBackupActionTracksQueue`（compat 0）

## com.blitz.downloader.cloud.PairingDeviceTest（1）

- `sendOverLoopback`（send 0）

## com.blitz.downloader.cloud.PairingScreenTest（4）

- `entranceAndReturn`（compat 0）
- `oversizedFormClearsPasswordAndCanCorrectInSameSession`（compat 0）
- `permissionBeforeResumeDenialAndLateResults`（compat 0）
- `syntheticFormKeyboardAndMask`（compat 0）

## com.blitz.downloader.data.DatabaseBackupTest（5）

- `completeRoomSnapshotPreservesWalTypesSchemaSequenceAndIdentity`（compat 0）
- `fileAndAuthorizedStreamRestoreUseValidatedSingleFile`（compat 0）
- `interruptedAndCorruptCopiesDoNotPublishOrLoseRecoveryPoints`（compat 0）
- `largeMetadataAndConcurrentWriterKeepTransactionView`（compat 0）
- `legacyWalIsValidatedInIsolationAndUnknownLinksNeverDeleted`（compat 0）

## com.blitzfeng.blitzwatch.CachePlaybackTest（34）

- `automaticReplacementInvalidatesSelectionAndOpenConfirmation`（full 0）
- `countChangesAndNewItemsKeepActiveQueue`（count 0）
- `disabledDoesNotWriteOrPreload`（full 0）
- `independentStorageFailuresAndRetry`（full 0）
- `interruptedPointRemovedCandidateAndRetry`（full 0）
- `interruptedThenIndependentNext`（full 0）
- `isolationDropsOfflineDrafts`（full 0）
- `lateStorageWritesAcrossBothEntrances`（full 0）
- `lazyOfflineProbeAndCancel`（full 0）
- `loopWithoutCandidatesAndMobileNotice`（full 0）
- `managementScreens`（full 0）
- `narrowOfflineAnchorAndNewVersion`（full 0）
- `offlineCandidatesAndRecovery`（full 0）
- `offlineGrid10000`（scale1 0，scale2 0）
- `offlineGrid3000`（scale1 0，scale2 0）
- `offlineGrid5000`（scale1 0，scale2 0）
- `offlineLayoutsAndCarEditor`（full 0）
- `offlineManagementPlaybackAndRelease`（full 0）
- `oldReaderFailedUpdateThenSwapAndCorruption`（full 0）
- `p5RemovedWithCacheCopyAndOnlineExhaustion`（full 0）
- `pauseClearContinueCancel`（full 0）
- `playlistOutageKeepsMediaAndReplaysEdit`（sync1 0）
- `prefetch24`（full 0）
- `prefetch8`（full 0）
- `realCopyAfterClearAndOfflinePlayback`（full 0）
- `realMixedQueueAndExplicitFallback`（full 0）
- `removedCopyAndPlaylistPoint`（full 0）
- `sameVersionCopyResumesAtGap`（full 0）
- `shuffledMixedRound`（full 0）
- `sparseDownloadsAndBufferPressure`（full 0）
- `stopSlowNextOnBackgroundSeekClearOrScopeChange`（full 0）
- `storageBothLayouts`（full 0）
- `threePassesOfflineReopenClearAndRetry`（full 0）
- `throttledHandoffAndCancellation`（full 0）

## com.blitzfeng.blitzwatch.ConnectionScreenTest（6）

- `bothThemesAndWindowsAllowScrollingToEveryFieldAndAction`（full 0）
- `cancelPairedSwitchPreservesEncryptedConnection`（full 0）
- `manualLoginSelectionSaveRestartExpiredSessionAndSwitch`（manual 0，full 0）
- `missingPairedTargetNeverSelectsOtherPublication`（full 0）
- `navigateFromBothEntrancesAndKeepDraftOnlyDuringRecreation`（full 0）
- `twoProcessesPairOverLoopback`（receive 0）

## com.blitzfeng.blitzwatch.CoverLoaderTest（2）

- `corruptCancelAndEvict`（full 0）
- `dedupOfflineChangedIsolationAndSampling`（full 0）

## com.blitzfeng.blitzwatch.HomeWindowTest（2）

- `offlineWindowsAtThreeScales`（full 0，scale1 0，scale2 0）
- `tiesMissingDatesRemovalAndRevisionIsolation`（full 0）

## com.blitzfeng.blitzwatch.KeystoreConnectionTest（1）

- `authenticatedRestoreRandomIvNoPlaintextAndFailedWritePreservesOldRecord`（full 0）

## com.blitzfeng.blitzwatch.LibraryScreenTest（9）

- `correctRejectedRestoreFromSettings`（full 0）
- `customCountAndKeyboard`（full 0）
- `dualLayoutsDayNightLargeTextAndReturn`（full 0）
- `failuresKeepSnapshotAndNoticeOnlyOnceOnHome`（full 0）
- `isolationAndLateScopeOnBothPages`（full 0）
- `manualBothRoutesAndBack`（full 0）
- `readFailureBlocksOnlyPersistentOrderAndRetryRestoresIt`（full 0）
- `restartWithFailureUsesInlineStatusAndReadRetry`（full 0）
- `syncLayoutsConflictAndReturn`（full 0）

## com.blitzfeng.blitzwatch.LibraryWorkflowTest（3）

- `cancellationInsideTransactionRollsBackRowsAndRevision`（full 0）
- `queuedQueriesCannotReturnAfterSwitchingAwayAndBack`（full 0）
- `upgradeRetryCoalescingOfflineAndLateResponse`（full 0）

## com.blitzfeng.blitzwatch.OfflineManagementTest（4）

- `localAgeRemovalAndVersionGuard`（full 0）
- `offlineRoundReopensAndAnotherLibraryCannotAffectAge`（full 0）
- `statusesAutomaticAndQuotaAtStartup`（full 0）
- `tenThousandAndStaleSelections`（full 0）

## com.blitzfeng.blitzwatch.OfflineRepositoryTest（1）

- `membershipsReopenPauseAndExclusion`（full 0）

## com.blitzfeng.blitzwatch.PairingScreenTest（3）

- `inactiveQrAcrossSizes`（full 0）
- `offlineRefreshManualAndBack`（full 0）
- `refreshAndPauseInvalidateTheDisplayedSession`（full 0）

## com.blitzfeng.blitzwatch.PlaybackTest（36）

- `automaticDraftCancelSaveAndPending`（full 0）
- `carAndPhoneCountEditorAndManualChanges`（full 0）
- `changedContentDoesNotUseOldPosition`（full 0）
- `coldDeniedFocusDoesNotRecordAnotherView`（full 0）
- `coldEndedDoesNotAutoplay`（full 0）
- `coldPausedKeepsManualPause`（full 0）
- `coldPlayingOnlyOnceAndPassiveBackground`（full 0）
- `coldWithoutPointStaysHome`（full 0）
- `deniedFocusAndFailedNextKeepPlayableLastFrame`（full 0）
- `directControllerUsesQueueFromSecondHalfAndNeverReplacesIt`（full 0）
- `expiryRetriesAndDisconnectedManualRecovery`（full 0）
- `filteredNaturalPlaybackControlsAndReturn`（full 0）
- `focusSignalsRespectManualPauseSwitchAndStaleGain`（full 0）
- `foregroundAndPausedReturns`（full 0）
- `foregroundWindowAndGlobalDispatch`（full 0）
- `immediateExitAndMissingDetails`（full 0）
- `isolationClosesManagementDraft`（full 0）
- `loginExpiryAndSkipWhenAvailable`（full 0）
- `loopWrapUsesSameControllerCommandsAndKeepsPause`（full 0）
- `modeGeometryThemeAndPreference`（full 0）
- `naturalShortClipsShareOneInactivityTimer`（full 0）
- `nonzeroSecondPassFailureAndBackgroundDuringBackoff`（full 0）
- `p5LayoutsAndFilteredCreation`（full 0）
- `p5ManageAndOrder`（full 0）
- `p5QuickChangeAfterCutAndRecycle`（full 0）
- `p5ResumeAndFilteredSources`（full 0）
- `pausedPreviewHighlightsOnlyThisReturn`（full 0）
- `previewCommitCancelAndLock`（full 0）
- `queueDetailsBothLayoutsAndHistoryClearing`（full 0）
- `queueLoadReplacementBackgroundAndScopeChange`（full 0）
- `randomResumeAcrossProcesses`（full 0，write 0，read 0）
- `rawMediaButtonsAndDisabledOrBackgroundSessions`（full 0）
- `staleLoadsAndTagOnlyRefresh`（full 0）
- `staleSeekAfterLoopReplacementAndBackground`（full 0）
- `tapDelayHideAndSheet`（full 0）
- `watchedQueriesAfterRealFrame`（full 0）

## com.blitzfeng.blitzwatch.PlaylistSyncTest（13）

- `automaticSourcesAfterMissedCycle`（sync1 0）
- `badBaseAndMismatchedReceiptStayBlocked`（sync1 0）
- `bothOrdersConverge`（sync1 0）
- `collisionAndOldRelation`（sync1 0）
- `concurrentEditFrozenAndPurged`（sync1 0）
- `coordinatorCoalescesAndRetainsFailure`（sync1 0）
- `earlierBackupKeepsPendingAndLocalState`（sync1 0）
- `failureReplayRecoveryAndIsolation`（sync1 0）
- `lateLocalDeleteKeepsExplicitChoicesButRemoteCycleResets`（sync1 0）
- `offlineChainPageRollbackAndLargeList`（sync1 0）
- `realRebindRejectsOfflineDraftAndRestoresOriginalSources`（sync1 0）
- `restoreNameCorrectionReplaysSameListAndKeepsTail`（sync1 0）
- `staleRestoreCorrectionCannotCrossDeletionCycle`（sync1 0）

## com.blitzfeng.blitzwatch.PlaylistTest（6）

- `actualRoundsFilteredPlaybackRemovalAndClear`（full 0）
- `completeResultsTransactionsIsolationAndReplay`（full 0）
- `invalidOnlyAfterCommitAndCleanupRechecksRelation`（full 0）
- `offlineAllowedButExpiredAndStaleSessionBlocked`（full 0）
- `pageValidationIsAtomicAndRollbackNeedsReview`（full 0）
- `quickReceiptsRecycleAndLaterRelationships`（full 0）

## com.blitzfeng.blitzwatch.ProbeNavigationTest（2）

- `explicitPortraitCanBeReleasedAndDisabledSteeringPersists`（full 0）
- `longPressRendersAndRetainsPausedItemAcrossRecreationThenExitsToEmptyHome`（full 0）

## com.blitzfeng.blitzwatch.ProbePlaybackTest（7）

- `closedDisabledAndEmptySessionsRejectStaleCommands`（full 0）
- `competingAudioFocusPausesAndStopsExternalControl`（full 0）
- `controllerWithoutKeySkipsFromSecondHalfAndCannotReplaceQueue`（full 0）
- `foregroundOnlyAndManualPauseSurvivesBackground`（full 0）
- `preparingAndErrorsNeverReportFalseSuccess`（full 0）
- `rawButtonRepeatsAndRapidPressesUseOnlyOneCommandPerCycle`（full 0）
- `windowOnlyObservesTargetKeysAndHistoryIsEphemeral`（full 0）

## com.blitzfeng.blitzwatch.SegmentCacheTest（5）

- `badRangesTruncationAndReclaimedFile`（full 0）
- `cancelDuringBlockedResponseReleasesGate`（full 0）
- `continuousPrefixThenOfflineHoleAndWriteFailure`（full 0）
- `quotaBoundariesAndDeferredEviction`（full 0）
- `seekHolesReopenAndAuthorization`（full 0）

## com.blitzfeng.blitzwatch.VideoHomeTest（11）

- `carFiltersAndWindows`（full 0）
- `changingLayoutOrScopeCannotSubmitOldDraft`（full 0）
- `coldStartOrder`（full 0）
- `dayNightSizesAndLastRow`（full 0）
- `deepOffsetDoesNotHideAnchorOnNarrowerCards`（full 0）
- `filteredNonZeroAnchorAndStaleDraftOnRefresh`（full 0）
- `missingAndLongFieldsRetainTheirOwnLines`（full 0）
- `narrowCarLargeCountAndLibraryStates`（full 0）
- `phoneDraftSearchCancelAndNoMatches`（full 0）
- `pullRefreshFailureAndAnchorAcrossColumnsAndSettings`（full 0）
- `savedGridRestoresNonZeroOffset`（full 0）

## com.blitzfeng.blitzwatch.VideoQueryTest（9）

- `migratePopulatedV1AndReopenWithoutLosingCatalog`（full 0）
- `migratePopulatedV2AndKeepWatched`（full 0）
- `migratePopulatedV3AndKeepRound`（full 0）
- `migratePopulatedV4AndKeepPending`（full 0）
- `migratePopulatedV5AndKeepOffline`（full 0）
- `migratePopulatedV6AndKeepAll`（full 0）
- `offlineCombinedWindowsMatchEveryIdAndRankAtThreeScales`（full 0，scale1 0，scale2 0）
- `stableKeysIntersectionAndLiteralSearch`（full 0）
- `watchedBelongsOnlyToThisDeviceSiteAccountAndLibrary`（full 0）

## com.blitzfeng.blitzwatch.ViewingTest（1）

- `largeRoundReopenRollbackAndClear`（full 0）

## com.blitzfeng.blitzwatch.WatchDatabaseTest（4）

- `auditActualWritesRepairAndSoftRemoval`（full 0）
- `measureFullImportReopenAndPages`（full 0，scale1 0，scale2 0）
- `scopesLabelsUnknownDatesAndOrdering`（full 0）
- `stalePlanAndMidTransactionFailureLeaveLastCompleteSnapshot`（full 0）

## com.blitzfeng.blitzwatch.WatchShellTest（3）

- `realPreferencesSurviveRecreationAndBothBackActions`（full 0）
- `rotationAndLargeTextKeepSettingsReachableInNarrowCarPreview`（full 0）
- `switchUsesOneToggleTargetAndHonorsDisabledState`（full 0）
