package com.mutzini.realtimemetro;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** A commute window starts: begin refreshing, and register the next window. */
public class AlarmRx extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        PollService.start(c);
        PollService.schedule(c, false);
    }
}
