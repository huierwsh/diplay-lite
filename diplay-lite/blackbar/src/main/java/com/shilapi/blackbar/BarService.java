package com.shilapi.blackbar;

import android.app.Service;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.IBinder;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

public class BarService extends Service {
    private View bar;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "hide".equals(intent.getAction())) {
            if (bar != null) {
                WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                try {
                    wm.removeView(bar);
                } catch (RuntimeException ignored) {
                }
                bar = null;
            }
            return START_NOT_STICKY;
        }
        applyBootFix();
        showBar();
        return START_STICKY;
    }

    private void applyBootFix() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String[][] cmds = {
                        {"wm", "overscan", "0,0,0,100"},
                        {"wm", "density", "133"},
                        {"/data/local/tmp/tpi2c", "write", "/data/local/tmp/y500.bin"},
                };
                for (String[] argv : cmds) {
                    try {
                        Process p = new ProcessBuilder("su", "-c", join(argv)).start();

                        boolean exited = false;
                        for (int waited = 0; waited < 5000; waited += 100) {
                            Thread.sleep(100);
                            try {
                                p.exitValue();
                                exited = true;
                                break;
                            } catch (IllegalThreadStateException ignored) {
                            }
                        }
                        if (!exited) p.destroy();
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "blackbar-bootfix").start();
    }

    private static String join(String[] argv) {
        StringBuilder sb = new StringBuilder();
        for (String a : argv) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(a);
        }
        return sb.toString();
    }

    private synchronized void showBar() {
        if (bar != null) return;
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, 100,
                WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);

        lp.gravity = Gravity.BOTTOM | Gravity.FILL_HORIZONTAL;
        lp.y = -100;
        View v = new View(this);
        v.setBackgroundColor(Color.BLACK);
        try {
            wm.addView(v, lp);
            bar = v;
        } catch (RuntimeException ignored) {

        }
    }

    @Override
    public void onDestroy() {
        if (bar != null) {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            try {
                wm.removeView(bar);
            } catch (RuntimeException ignored) {
            }
            bar = null;
        }
        super.onDestroy();
    }
}
