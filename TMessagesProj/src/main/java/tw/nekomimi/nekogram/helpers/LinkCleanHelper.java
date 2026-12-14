package tw.nekomimi.nekogram.helpers;

import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import xyz.nextalone.nagram.NaConfig;

/**
 * Removes well-known tracking parameters (utm_*, fbclid, igsh, si, ...) from http(s) links.
 * Only parameters on the lists below are removed; every other part of the link is kept as is.
 */
public final class LinkCleanHelper {

    private LinkCleanHelper() {
    }

    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s<>\"]+", Pattern.CASE_INSENSITIVE);

    /** Removed on every site. */
    private static final Set<String> GLOBAL_PARAMS = new HashSet<>(Arrays.asList(
            "fbclid", "gclid", "gclsrc", "dclid", "gbraid", "wbraid", "msclkid", "yclid", "twclid", "ttclid",
            "li_fat_id", "mc_cid", "mc_eid", "_hsenc", "_hsmi", "__hssc", "__hstc", "__hsfp", "hsctatracking",
            "igshid", "igsh", "oly_anon_id", "oly_enc_id", "rb_clickid", "s_cid", "wickedid", "vero_id",
            "mkt_tok", "_openstat", "ref_src", "ref_url", "spm", "share_from", "xmt"
    ));

    private static boolean isGlobalTracking(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.startsWith("utm_") || GLOBAL_PARAMS.contains(n);
    }

    /** Removed only on the given sites, where they are known to be share/tracking ids. */
    private static boolean isSiteTracking(String host, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (hostIs(host, "youtube.com") || hostIs(host, "youtu.be") || hostIs(host, "music.youtube.com")) {
            return n.equals("si") || n.equals("pp") || n.equals("feature");
        }
        if (hostIs(host, "open.spotify.com")) {
            return n.equals("si") || n.equals("context") || n.equals("nd");
        }
        if (hostIs(host, "x.com") || hostIs(host, "twitter.com")) {
            return n.equals("s") || n.equals("t");
        }
        if (hostIs(host, "instagram.com") || hostIs(host, "threads.net") || hostIs(host, "threads.com")) {
            return n.equals("igsh") || n.equals("img_index");
        }
        if (hostIs(host, "tiktok.com")) {
            return n.equals("_r") || n.equals("_t") || n.equals("is_from_webapp") || n.equals("sender_device")
                    || n.equals("sender_web_id") || n.equals("share_app_id") || n.equals("share_item_id")
                    || n.equals("share_link_id") || n.equals("timestamp") || n.equals("u_code") || n.equals("user_id")
                    || n.equals("tt_from") || n.equals("checksum") || n.equals("sec_user_id");
        }
        if (hostIs(host, "reddit.com")) {
            return n.equals("share_id") || n.equals("rdt");
        }
        if (hostIs(host, "amazon.com") || hostIs(host, "amazon.com.tr") || hostIs(host, "amazon.de")) {
            return n.equals("ref") || n.equals("ref_") || n.startsWith("pd_rd_") || n.startsWith("pf_rd_")
                    || n.equals("content-id") || n.equals("psc") || n.equals("th");
        }
        return false;
    }

    private static boolean hostIs(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    public static boolean isEnabled() {
        try {
            return NaConfig.INSTANCE.getCleanTrackingLinks().Bool();
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** Returns the cleaned link, or the input unchanged if it is not an http(s) link or nothing was removed. */
    public static String cleanUrl(String url) {
        if (TextUtils.isEmpty(url)) {
            return url;
        }
        try {
            int q = url.indexOf('?');
            if (q < 0) {
                return url;
            }
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                return url;
            }
            host = host.toLowerCase(Locale.ROOT);
            int hash = url.indexOf('#', q);
            String base = url.substring(0, q);
            String query = hash >= 0 ? url.substring(q + 1, hash) : url.substring(q + 1);
            String fragment = hash >= 0 ? url.substring(hash) : "";

            StringBuilder kept = new StringBuilder();
            boolean removed = false;
            for (String part : query.split("&", -1)) {
                if (part.isEmpty()) {
                    continue;
                }
                int eq = part.indexOf('=');
                String name = Uri.decode(eq >= 0 ? part.substring(0, eq) : part);
                if (isGlobalTracking(name) || isSiteTracking(host, name)) {
                    removed = true;
                    continue;
                }
                if (kept.length() > 0) {
                    kept.append('&');
                }
                kept.append(part);
            }
            if (!removed) {
                return url;
            }
            return kept.length() > 0 ? base + "?" + kept + fragment : base + fragment;
        } catch (Throwable e) {
            return url;
        }
    }

    public static String cleanUrlIfEnabled(String url) {
        return isEnabled() ? cleanUrl(url) : url;
    }

    /**
     * Cleans every plain http(s) link inside the text. Spans (formatting, mentions, custom emoji)
     * are kept because the text is edited in place with SpannableStringBuilder.replace.
     */
    public static CharSequence cleanText(CharSequence text) {
        if (text == null || text.length() == 0) {
            return text;
        }
        try {
            String plain = text.toString();
            if (!plain.contains("?")) {
                return text;
            }
            Matcher m = URL_PATTERN.matcher(plain);
            SpannableStringBuilder out = null;
            int shift = 0;
            while (m.find()) {
                String found = m.group();
                // do not swallow sentence punctuation that follows a link
                int end = found.length();
                while (end > 0 && ".,;:!)]}'".indexOf(found.charAt(end - 1)) >= 0) {
                    end--;
                }
                String link = found.substring(0, end);
                String cleaned = cleanUrl(link);
                if (cleaned.equals(link)) {
                    continue;
                }
                if (out == null) {
                    out = new SpannableStringBuilder(text);
                }
                int start = m.start() + shift;
                out.replace(start, start + link.length(), cleaned);
                shift += cleaned.length() - link.length();
            }
            return out == null ? text : out;
        } catch (Throwable e) {
            return text;
        }
    }

    public static CharSequence cleanTextIfEnabled(CharSequence text) {
        return isEnabled() ? cleanText(text) : text;
    }
}
