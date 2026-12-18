package com.mutzini.realtimemetro;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Alarms are cleared on reboot and clock changes: register the next commute window again. */
public class BootRx extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        PollService.schedule(c, true);
        MetroWidget.update(c);
    }
}
