package com.shilapi.blackbar;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

public class MainActivity extends Activity {
    private static boolean toggle;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent i = new Intent(this, BarService.class);
        if (toggle) i.setAction("hide");
        toggle = !toggle;
        startService(i);
        finish();
    }
}
