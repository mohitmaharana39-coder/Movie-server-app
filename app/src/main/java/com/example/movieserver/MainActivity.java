package com.example.movieserver;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends AppCompatActivity {
    private static final String PREFS = "movie_prefs";
    private static final String KEY_URI = "folder_uri";
    private TextView statusText;
    private Button toggleBtn;
    private Uri folderUri;

    private final ActivityResultLauncher<Uri> folderPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri != null) {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    folderUri = uri;
                    getSharedPreferences(PREFS, MODE_PRIVATE)
                            .edit().putString(KEY_URI, uri.toString()).apply();
                    updateUi();
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String saved = sp.getString(KEY_URI, null);
        if (saved != null) folderUri = Uri.parse(saved);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 48, 48, 48);

        statusText = new TextView(this);
        statusText.setTextSize(17);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, 0, 0, 40);

        Button pickBtn = new Button(this);
        pickBtn.setText("Pick Movies Folder");
        pickBtn.setOnClickListener(v -> folderPicker.launch(null));

        toggleBtn = new Button(this);
        toggleBtn.setOnClickListener(v -> {
            if (ServerService.isRunning) {
                stopService(new Intent(this, ServerService.class));
                ServerService.isRunning = false;
            } else {
                if (folderUri == null) {
                    Toast.makeText(this, "Pick a movies folder first", Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent svc = new Intent(this, ServerService.class);
                svc.putExtra(ServerService.EXTRA_URI, folderUri.toString());
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                ServerService.isRunning = true;
            }
            updateUi();
        });

        root.addView(statusText);
        root.addView(pickBtn);
        root.addView(toggleBtn);
        setContentView(root);
        updateUi();
    }

    private void updateUi() {
        String ip = getLocalIp();
        if (ServerService.isRunning) {
            statusText.setText("Server RUNNING\n\nOpen on TV browser:\nhttp://" + ip + ":" + MovieHttpServer.PORT);
            toggleBtn.setText("Stop Server");
        } else {
            String folder = folderUri == null ? "None selected" : "Folder selected";
            statusText.setText("Server Stopped\n(" + folder + ")");
            toggleBtn.setText("Start Server");
        }
    }

    private String getLocalIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "10.35.6.233";
    }
}
