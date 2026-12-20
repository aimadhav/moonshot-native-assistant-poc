    private void dispatchMoonshotReply() {
        long callbackMs = SystemClock.elapsedRealtime();
        Handler handler = new Handler(Looper.getMainLooper());
        PowerManager.WakeLock startup = context.getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Moonshot:AlexaStartup");
        startup.setReferenceCounted(false);
        var result = new ResultReceiver(handler) {
            @Override protected void onReceiveResult(int code, Bundle data) {
                if (startup.isHeld()) startup.release();
                if (code == Activity.RESULT_OK) {
                    replyAcknowledgements++;
                    log("MOONSHOT_CONVERSATION_COMPLETE count=" + replyAcknowledgements);
                } else if (code == io.moonshot.realtime.ConversationService.WAKE_REARM) {
                    log("MOONSHOT_CONVERSATION_FAILED_REARMING");
                } else {
                    failed = true;
                    log("MOONSHOT_CONVERSATION_FAILED");
                }
                eventReady.release();
            }
        };
        Parcel parcel = Parcel.obtain();
        ResultReceiver completion;
        try {
            result.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            completion = ResultReceiver.CREATOR.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
        startup.acquire(15_000);
        boolean burstAudio = "true".equals(args.getString("alexaBurstAudio"));
        if (io.moonshot.realtime.ConversationService.startFromHardwareWake(context, callbackMs, completion, burstAudio)) {
            log("MOONSHOT_CONVERSATION_REQUESTED");
        } else {
            result.send(Activity.RESULT_CANCELED, null);
        }
    }

