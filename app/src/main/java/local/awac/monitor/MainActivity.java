package local.awac.monitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private final ExecutorService requests = Executors.newFixedThreadPool(2);
    private ConnectionSettings settings;
    private Button refresh;
    private TextView gatewayAddress;
    private TextView connectionState;
    private TextView lastChecked;
    private TextView residentHeading;
    private TextView catalogHeading;
    private LinearLayout sections;
    private LinearLayout residentRows;
    private LinearLayout catalogRows;
    private int refreshId;
    private int pending;
    private int failures;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = new ConnectionSettings(this);
        buildScreen();
        refresh();
    }

    @Override
    protected void onDestroy() {
        refreshId++;
        requests.shutdownNow();
        super.onDestroy();
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets edges = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom);
                return insets;
            });
        }
        FrameLayout page = new FrameLayout(this);
        scroll.addView(page);
        LinearLayout content = column();
        content.setPadding(dp(20), dp(12), dp(20), dp(24));
        int width = getResources().getConfiguration().screenWidthDp > 680
                ? dp(680) : FrameLayout.LayoutParams.MATCH_PARENT;
        page.addView(content, new FrameLayout.LayoutParams(
                width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = label(19, R.color.accent, true);
        brand.setText(R.string.app_name);
        brand.setLetterSpacing(0.12f);
        toolbar.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        Button connection = button(R.string.connection, false);
        connection.setOnClickListener(view -> editConnection());
        toolbar.addView(connection);
        content.addView(toolbar);
        addDivider(content, 12);

        TextView title = heading(R.string.screen_title, 32);
        add(content, title, 24);

        gatewayAddress = label(14, R.color.secondary_text, false);
        gatewayAddress.setTextIsSelectable(true);
        add(content, gatewayAddress, 4);

        LinearLayout status = panel();
        status.setPadding(dp(16), dp(10), dp(12), dp(10));
        status.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout statusText = column();
        connectionState = label(15, R.color.primary_text, true);
        connectionState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusText.addView(connectionState);
        lastChecked = label(13, R.color.secondary_text, false);
        add(statusText, lastChecked, 4);
        status.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1));
        refresh = button(R.string.refresh, true);
        refresh.setOnClickListener(view -> refresh());
        status.addView(refresh);
        add(content, status, 16);

        sections = column();
        residentHeading = heading(R.string.resident, 18);
        add(sections, residentHeading, 24);
        residentRows = panel();
        residentRows.setOrientation(LinearLayout.VERTICAL);
        add(sections, residentRows, 8);
        catalogHeading = heading(R.string.catalog, 18);
        add(sections, catalogHeading, 24);
        catalogRows = panel();
        catalogRows.setOrientation(LinearLayout.VERTICAL);
        add(sections, catalogRows, 8);
        content.addView(sections);
        setContentView(scroll);
    }

    private void refresh() {
        int id = ++refreshId;
        String address = settings.address();
        gatewayAddress.setText(address);
        gatewayAddress.setVisibility(address.isEmpty() ? View.GONE : View.VISIBLE);
        refresh.setVisibility(address.isEmpty() ? View.GONE : View.VISIBLE);
        sections.setVisibility(View.GONE);
        lastChecked.setVisibility(View.VISIBLE);
        if (address.isEmpty()) {
            setConnectionState(R.string.disconnected, R.color.primary_text);
            lastChecked.setText(R.string.connect_hint);
            return;
        }
        final String token;
        try {
            token = settings.token();
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            setConnectionState(R.string.unreachable, R.color.error);
            lastChecked.setText(R.string.stored_token_failed);
            refresh.setEnabled(true);
            return;
        }
        setConnectionState(R.string.checking, R.color.primary_text);
        lastChecked.setVisibility(View.GONE);
        refresh.setEnabled(false);
        pending = 2;
        failures = 0;
        URI origin = Gateway.origin(address);
        requests.execute(() -> {
            Gateway.Result result = Gateway.resident(origin, token);
            runOnUiThread(() -> showResult(id, result, true));
        });
        requests.execute(() -> {
            Gateway.Result result = Gateway.catalog(origin, token);
            runOnUiThread(() -> showResult(id, result, false));
        });
    }

    private void showResult(int id, Gateway.Result result, boolean resident) {
        if (id != refreshId) {
            return;
        }
        LinearLayout rows = resident ? residentRows : catalogRows;
        TextView heading = resident ? residentHeading : catalogHeading;
        rows.removeAllViews();
        if (result.error != 0) {
            failures++;
            heading.setText(resident ? R.string.resident : R.string.catalog);
            String message = result.status == 0 ? getString(result.error)
                    : getString(result.error, result.status);
            showMessage(rows, message, R.color.error);
        } else {
            heading.setText(getString(resident ? R.string.resident_count : R.string.catalog_count,
                    result.models.size()));
            for (Gateway.Model model : result.models) {
                showModel(rows, model, resident);
            }
            if (result.models.isEmpty()) {
                showMessage(rows, getString(resident ? R.string.no_resident : R.string.no_catalog),
                        R.color.secondary_text);
            }
        }
        if (--pending == 0) {
            sections.setVisibility(View.VISIBLE);
            refresh.setEnabled(true);
            if (failures == 0) {
                setConnectionState(R.string.connected, R.color.accent);
            } else {
                setConnectionState(failures == 1 ? R.string.partial : R.string.unreachable,
                        R.color.error);
            }
            lastChecked.setText(getString(R.string.checked_at,
                    DateFormat.getTimeFormat(this).format(new Date())));
            lastChecked.setVisibility(View.VISIBLE);
        }
    }

    private void showModel(LinearLayout rows, Gateway.Model model, boolean resident) {
        if (rows.getChildCount() > 0) {
            addDivider(rows, 0);
        }
        LinearLayout row = column();
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        TextView name = label(15, R.color.primary_text, true);
        name.setText(model.name);
        name.setTextIsSelectable(true);
        row.addView(name);

        if (resident) {
            List<String> details = new ArrayList<>(3);
            if (!model.device.isEmpty() && !"null".equals(model.device)) {
                details.add(model.device);
            }
            if (model.contextLength > 0) {
                details.add(getString(R.string.model_context,
                        NumberFormat.getIntegerInstance().format(model.contextLength)));
            }
            if (model.vramBytes >= 0) {
                details.add(getString(R.string.model_vram,
                        Formatter.formatFileSize(this, model.vramBytes)));
            }
            if (!details.isEmpty()) {
                TextView metadata = label(13, R.color.secondary_text, false);
                metadata.setText(String.join("  ·  ", details));
                add(row, metadata, 4);
            }
        }
        rows.addView(row);
    }

    private void editConnection() {
        LinearLayout form = column();
        form.setPadding(dp(24), dp(12), dp(24), 0);
        TextView help = label(14, R.color.secondary_text, false);
        help.setText(R.string.server_help);
        form.addView(help);
        TextView addressLabel = label(14, R.color.primary_text, true);
        addressLabel.setText(R.string.server_address);
        add(form, addressLabel, 18);
        EditText address = new EditText(this);
        address.setId(View.generateViewId());
        addressLabel.setLabelFor(address.getId());
        address.setSingleLine(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setText(settings.address());
        form.addView(address, new LinearLayout.LayoutParams(-1, -2));

        TextView tokenLabel = label(14, R.color.primary_text, true);
        tokenLabel.setText(R.string.server_token);
        add(form, tokenLabel, 12);
        EditText token = new EditText(this);
        token.setId(View.generateViewId());
        tokenLabel.setLabelFor(token.getId());
        token.setSingleLine(true);
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setSaveEnabled(false);
        token.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        try {
            token.setText(settings.token());
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            token.setError(getString(R.string.stored_token_failed));
        }
        form.addView(token, new LinearLayout.LayoutParams(-1, -2));

        // Treat an edited address as a new connection and require a fresh token entry.
        address.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable text) {
                token.setText("");
            }
        });
        ScrollView formScroll = new ScrollView(this);
        formScroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.connection)
                .setView(formScroll)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save_and_connect, null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(view -> saveConnection(dialog, address, token)));
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private void saveConnection(AlertDialog dialog, EditText address, EditText token) {
        final String origin;
        try {
            origin = Gateway.origin(address.getText().toString()).toString();
        } catch (IllegalArgumentException e) {
            address.setError(getString(R.string.invalid_address));
            address.requestFocus();
            return;
        }
        String secret = token.getText().toString().trim();
        if (!secret.matches("[!-~]*")) {
            token.setError(getString(R.string.invalid_token));
            token.requestFocus();
            return;
        }
        try {
            settings.save(origin, secret);
        } catch (GeneralSecurityException e) {
            token.setError(getString(R.string.save_failed));
            return;
        }
        dialog.dismiss();
        refresh();
    }

    private TextView heading(int text, int size) {
        TextView heading = label(size, R.color.primary_text, true);
        heading.setText(text);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            heading.setAccessibilityHeading(true);
        }
        return heading;
    }

    private void setConnectionState(int text, int color) {
        connectionState.setText(text);
        connectionState.setTextColor(getColor(color));
    }

    private void showMessage(LinearLayout panel, String message, int color) {
        TextView text = label(14, color, false);
        text.setPadding(dp(16), dp(13), dp(16), dp(13));
        text.setText(message);
        panel.addView(text);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout panel() {
        LinearLayout panel = new LinearLayout(this);
        GradientDrawable background = new GradientDrawable();
        background.setColor(getColor(R.color.surface));
        background.setCornerRadius(dp(8));
        background.setStroke(dp(1), getColor(R.color.line));
        panel.setBackground(background);
        return panel;
    }

    private TextView label(int size, int color, boolean medium) {
        TextView label = new TextView(this);
        label.setTextSize(size);
        label.setTextColor(getColor(color));
        label.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif",
                Typeface.NORMAL));
        return label;
    }

    private Button button(int text, boolean primary) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(getColor(primary ? R.color.accent_ink : R.color.primary_text));
        button.setBackgroundTintList(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{getColor(R.color.secondary_text),
                        getColor(primary ? R.color.accent : R.color.line)}));
        return button;
    }

    private void addDivider(LinearLayout parent, int top) {
        View line = new View(this);
        line.setBackgroundColor(getColor(R.color.line));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.topMargin = dp(top);
        parent.addView(line, params);
    }

    private void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
