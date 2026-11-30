package com.nembestil.pos3.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.webkit.WebView;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.Locale;

@CapacitorPlugin(name = "PageZoom")
public class PageZoomPlugin extends Plugin {
    private static final int DEFAULT_PERCENT = 100;
    private SharedPreferences preferences;

    private final WebViewListener navigationListener = new WebViewListener() {
        @Override
        public void onPageCommitVisible(WebView view, String url) {
            String host = installationHost(view, url);
            applyZoom(view, host == null ? DEFAULT_PERCENT : savedPercent(host));
        }
    };

    @Override
    public void load() {
        preferences = getContext().getSharedPreferences("pos_page_zoom", Context.MODE_PRIVATE);
        getBridge().addWebViewListener(navigationListener);
    }

    @Override
    protected void handleOnDestroy() {
        getBridge().removeWebViewListener(navigationListener);
        super.handleOnDestroy();
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            WebView view = getBridge().getWebView();
            String host = callerHost(view, call);
            JSObject status = new JSObject();
            status.put("supported", host != null);
            if (host != null) {
                int percent = savedPercent(host);
                applyZoom(view, percent);
                status.put("percent", percent);
            }
            call.resolve(status);
        });
    }

    @PluginMethod
    public void setZoom(PluginCall call) {
        Integer percent = call.getInt("percent");
        if (percent == null || !isZoomStep(percent)) {
            call.reject("Unsupported page zoom level.");
            return;
        }

        getActivity().runOnUiThread(() -> {
            WebView view = getBridge().getWebView();
            String host = callerHost(view, call);
            if (host == null) {
                call.unavailable("Page zoom is unavailable for this WebView page.");
                return;
            }

            applyZoom(view, percent);
            preferences.edit().putInt(host, percent).apply();
            JSObject result = new JSObject();
            result.put("percent", percent);
            call.resolve(result);
        });
    }

    private String callerHost(WebView view, PluginCall call) {
        String host = installationHost(view, view.getUrl());
        return host != null && host.equals(call.getString("host")) ? host : null;
    }

    private String installationHost(WebView view, String url) {
        if (url == null || view.getSettings().getUseWideViewPort()) return null;
        Uri page = Uri.parse(url);
        String host = page.getHost();
        return host != null && "https".equals(page.getScheme()) && getBridge().getAppAllowNavigationMask().matches(host)
            ? host.toLowerCase(Locale.ROOT)
            : null;
    }

    private int savedPercent(String host) {
        int percent = preferences.getInt(host, DEFAULT_PERCENT);
        return isZoomStep(percent) ? percent : DEFAULT_PERCENT;
    }

    private static boolean isZoomStep(int percent) {
        return percent >= 80 && percent <= 130 && percent % 10 == 0;
    }

    private static void applyZoom(WebView view, int percent) {
        // The native API uses physical pixels. Zero restores the page's default scale.
        float density = view.getResources().getDisplayMetrics().density;
        view.setInitialScale(percent == DEFAULT_PERCENT ? 0 : Math.round(percent * density));
    }
}
