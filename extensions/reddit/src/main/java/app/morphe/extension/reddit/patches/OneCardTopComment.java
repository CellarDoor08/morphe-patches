/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;

import androidx.annotation.Nullable;

import com.reddit.session.Session;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.requests.Requester;

/**
 * Fetches, caches, and draws up to {@link #MAX_COMMENTS} optional top-comment cards for text,
 * web-link, and media posts in {@link OneCardFeedPatch} (below the post when stacked, or in the
 * right pane of {@link OneCardBookSpread}) whenever enough space remains.
 * <p>
 * Cards are drawn directly on the post's outer Box, so tapping them natively opens the full post.
 * Session tokens are only ever read in memory from Reddit's own {@link Session} and sent strictly
 * to Reddit's own HTTPS API hosts with redirects disabled.
 */
@SuppressWarnings("unused")
public final class OneCardTopComment {

    /**
     * A parsed, display-ready top-level comment.
     */
    static final class TopComment {
        final String author;
        final String body;
        final int score;
        final boolean scoreHidden;

        TopComment(String author, String body, int score, boolean scoreHidden) {
            this.author = author;
            this.body = body;
            this.score = score;
            this.scoreHidden = scoreHidden;
        }
    }

    /**
     * Vertical space (in dp, including surrounding gaps) needed to reserve 1 or 2 comment cards
     * in {@link OneCardFeedPatch.BalancedArrangement}. Zero means that count is unavailable.
     */
    record CommentPlan(int oneCardDp, int minOneCardDp, int twoCardDp, int minTwoCardDp) {
        static final CommentPlan NONE = new CommentPlan(0, 0, 0, 0);
    }

    private enum FetchStatus {
        FOUND,
        EMPTY,
        FAILED
    }

    private record FetchResult(FetchStatus status, List<TopComment> comments) {
        static final FetchResult EMPTY = new FetchResult(FetchStatus.EMPTY, Collections.emptyList());
        static final FetchResult FAILED = new FetchResult(FetchStatus.FAILED, Collections.emptyList());

        static FetchResult found(List<TopComment> comments) {
            return new FetchResult(FetchStatus.FOUND, Collections.unmodifiableList(new ArrayList<>(comments)));
        }
    }

    private record CacheEntry(List<TopComment> comments, long expiresAtMs) {
    }

    static final int MAX_COMMENTS = 2;
    static final float MIN_CARD_HEIGHT_DP = 76f;
    static final float GAP_ABOVE_DP = 18f;
    static final float GAP_BETWEEN_DP = 16f;
    static final float GAP_BELOW_DP = 16f;

    private static final float MAX_GAP_BETWEEN_DP = 24f;
    private static final float TWO_CARD_EXTRA_BREATHING_DP = 12f;
    private static final float PLAN_ROUNDING_CUSHION_DP = 2f;
    private static final float LARGE_FEED_WIDTH_DP = 560f;
    private static final float SCALE_CARD_WIDTH_MIN_DP = 320f;
    private static final float SCALE_CARD_WIDTH_MAX_DP = 500f;
    private static final float LARGE_SCREEN_MIN_SCALE = 1.18f;
    private static final float LARGE_SCREEN_MAX_SCALE = 1.26f;
    private static final float MAX_EFFECTIVE_TEXT_SCALE = 1.45f;
    private static final float CORNER_DP = OneCardFeedPatch.HERO_CORNER_DP;
    private static final float MIN_CARD_WIDTH_DP = 140f;
    private static final float PAD_HORIZONTAL_DP = 16f;
    private static final float PAD_VERTICAL_DP = 13f;
    private static final float HEADER_GAP_DP = 8f;
    private static final float ACCENT_BAR_WIDTH_DP = 2.5f;
    private static final float ACCENT_BAR_HEIGHT_DP = 11f;
    private static final float ACCENT_BAR_GAP_DP = 7f;
    private static final float SCORE_GAP_DP = 8f;
    private static final float RIM_WIDTH_DP = 1f;
    private static final float MAX_TOP_SETTLE_DP = 10f;
    private static final float LABEL_TEXT_SP = 10f;
    private static final float AUTHOR_TEXT_SP = 12f;
    private static final float SCORE_TEXT_SP = 11.5f;
    private static final float BODY_TEXT_SP = 13.5f;
    private static final float BODY_LINE_MULTIPLIER = 1.24f;
    private static final int MAX_BODY_LINES_SINGLE = 10;
    private static final int MIN_BODY_LINES_PAIR = 4;
    private static final int MAX_BODY_LINES_PAIR = 8;
    private static final int MAX_RAW_MARKDOWN_CHARS = 2000;

    private static final String POST_ID_PREFIX = "t3_";
    private static final Pattern SAFE_BARE_ID = Pattern.compile("[A-Za-z0-9_]+");
    private static final String AUTO_MODERATOR = "AutoModerator";
    private static final String DELETED_MARKER = "[deleted]";
    private static final String REMOVED_MARKER = "[removed]";
    private static final String SPOILER_ONLY = "████";

    // Reddit 2026.40.0's own PostComments persisted GraphQL query.
    private static final String GQL_ENDPOINT = "https://gql-fed.reddit.com";
    private static final String GQL_OPERATION_NAME = "PostComments";
    private static final String GQL_OPERATION_HASH =
            "dbf0d56d3f416e9c586c7ef7096d1467d0625d11626fd30c2295b98fd95a81ba";
    private static final String OAUTH_COMMENTS_PREFIX = "https://oauth.reddit.com/comments/";
    private static final String PUBLIC_COMMENTS_PREFIX = "https://www.reddit.com/comments/";
    private static final String REST_QUERY = "?sort=top&limit=15&depth=1&raw_json=1";
    private static final int FETCH_COMMENT_COUNT = 15;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 6_000;
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;

    private static final int MAX_CACHE_ENTRIES = 200;
    private static final int MAX_HIDDEN_POSTS = 400;
    private static final long DEBOUNCE_MS = 180L;
    private static final long SUCCESS_TTL_MS = 15 * 60_000L;
    private static final long EMPTY_TTL_MS = 5 * 60_000L;
    private static final long FAILURE_TTL_MS = 45_000L;
    private static final long NO_SESSION_RETRY_MS = 5_000L;

    private static final float[] RIM_STOPS = { 0f, 0.40f, 0.65f, 1f };
    private static final int[] RIM_COLORS = new int[4];

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService FETCH_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "morphe-onecard-comment");
        thread.setDaemon(true);
        return thread;
    });

    private static final LruCache<String, CacheEntry> cache = new LruCache<>(MAX_CACHE_ENTRIES);
    private static final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private static final Set<String> hiddenPosts = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_HIDDEN_POSTS;
                }
            }));

    private static volatile WeakReference<Session> sessionRef = new WeakReference<>(null);
    @Nullable
    private static volatile String cachedUserAgent;
    @Nullable
    private static volatile String pendingSessionPostId;
    @Nullable
    private static String pendingPostId;
    private static final Runnable DISPATCH_PENDING = OneCardTopComment::dispatchPending;

    // Reusable drawing objects (main thread only).
    private static final Paint FILL_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint RIM_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint ACCENT_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final TextPaint LABEL_PAINT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final TextPaint AUTHOR_PAINT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final TextPaint SCORE_PAINT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final TextPaint BODY_PAINT = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF CARD_RECT = new RectF();
    private static final RectF ACCENT_RECT = new RectF();

    static {
        FILL_PAINT.setStyle(Paint.Style.FILL);
        RIM_PAINT.setStyle(Paint.Style.STROKE);
        ACCENT_PAINT.setStyle(Paint.Style.FILL);

        Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        LABEL_PAINT.setTypeface(medium);
        LABEL_PAINT.setLetterSpacing(0.07f);
        AUTHOR_PAINT.setTypeface(medium);
        SCORE_PAINT.setTypeface(medium);
        SCORE_PAINT.setFontFeatureSettings("tnum");
        BODY_PAINT.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
    }

    private OneCardTopComment() {
    }

    /**
     * Injection point. Remembers Reddit's active {@link Session} when its own auth interceptor runs.
     */
    public static void onSessionObserved(@Nullable Object session) {
        if (!OneCardFeedPatch.isEnabled() || !(session instanceof Session redditSession)) {
            return;
        }
        if (sessionRef.get() != redditSession) {
            sessionRef = new WeakReference<>(redditSession);
            String retryId = pendingSessionPostId;
            if (retryId != null) {
                pendingSessionPostId = null;
                cache.remove(retryId);
                MAIN_HANDLER.post(() -> requestIfNeeded(retryId));
            }
        }
    }

    /**
     * Marks spoiler and quarantined posts so their comments are never previewed in the feed.
     */
    static void onPostLinkMetadata(@Nullable String postId, boolean spoilerOrQuarantined) {
        String fullId = normalizeFullId(postId);
        if (fullId == null) {
            return;
        }
        if (spoilerOrQuarantined) {
            hiddenPosts.add(fullId);
            cache.remove(fullId);
        }
    }

    /**
     * @return The cached top comments (up to {@link #MAX_COMMENTS}) for {@code postId},
     *         or an empty list if not yet loaded or unavailable.
     */
    static List<TopComment> getCached(@Nullable String postId) {
        String fullId = normalizeFullId(postId);
        if (fullId == null || hiddenPosts.contains(fullId)) {
            return Collections.emptyList();
        }
        CacheEntry entry = cache.get(fullId);
        if (entry == null || SystemClock.uptimeMillis() >= entry.expiresAtMs()) {
            return Collections.emptyList();
        }
        return entry.comments();
    }

    /**
     * Schedules a debounced background fetch for the currently focused post's top comments.
     */
    static void requestIfNeeded(@Nullable String postId) {
        if (!OneCardFeedPatch.isEnabled()) {
            return;
        }
        String fullId = normalizeFullId(postId);
        if (fullId == null || !shouldFetch(fullId)) {
            return;
        }
        pendingPostId = fullId;
        MAIN_HANDLER.removeCallbacks(DISPATCH_PENDING);
        MAIN_HANDLER.postDelayed(DISPATCH_PENDING, DEBOUNCE_MS);
    }

    private static void dispatchPending() {
        String fullId = pendingPostId;
        pendingPostId = null;
        if (fullId == null || !shouldFetch(fullId) || !inFlight.add(fullId)) {
            return;
        }
        FETCH_EXECUTOR.execute(() -> runFetch(fullId));
    }

    private static boolean shouldFetch(String fullId) {
        if (hiddenPosts.contains(fullId) || inFlight.contains(fullId)) {
            return false;
        }
        CacheEntry entry = cache.get(fullId);
        return entry == null || SystemClock.uptimeMillis() >= entry.expiresAtMs();
    }

    private static void runFetch(String fullId) {
        boolean retryOnSession = false;
        try {
            final String token = getActiveBearerToken();
            final FetchResult result = fetchTopComment(fullId, token);
            final long now = SystemClock.uptimeMillis();
            final long ttl = switch (result.status()) {
                case FOUND -> SUCCESS_TTL_MS;
                case EMPTY -> EMPTY_TTL_MS;
                case FAILED -> token == null ? NO_SESSION_RETRY_MS : FAILURE_TTL_MS;
            };
            cache.put(fullId, new CacheEntry(result.comments(), now + ttl));
            if (result.status() == FetchStatus.FOUND && !result.comments().isEmpty()) {
                if (fullId.equals(pendingSessionPostId)) {
                    pendingSessionPostId = null;
                }
                MAIN_HANDLER.post(() -> OneCardFeedPatch.onTopCommentLoaded(fullId));
            } else if (result.status() == FetchStatus.FAILED && token == null) {
                retryOnSession = true;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardTopComment fetch failure", ex);
            cache.put(fullId, new CacheEntry(
                    Collections.emptyList(), SystemClock.uptimeMillis() + FAILURE_TTL_MS));
        } finally {
            inFlight.remove(fullId);
            if (retryOnSession) {
                pendingSessionPostId = fullId;
            }
        }
    }

    // region Network fetching & parsing.

    private static FetchResult fetchTopComment(String fullId, @Nullable String token) {
        final String bareId = fullId.substring(POST_ID_PREFIX.length());
        if (!SAFE_BARE_ID.matcher(bareId).matches()) {
            return FetchResult.EMPTY;
        }

        if (token != null) {
            FetchResult gql = fetchFromGraphQl(fullId, token);
            if (gql.status() != FetchStatus.FAILED) {
                return gql;
            }
            FetchResult oauth = fetchFromRest(OAUTH_COMMENTS_PREFIX + bareId + REST_QUERY, token);
            if (oauth.status() != FetchStatus.FAILED) {
                return oauth;
            }
            return FetchResult.FAILED;
        }

        return fetchFromRest(PUBLIC_COMMENTS_PREFIX + bareId + ".json" + REST_QUERY, null);
    }

    private static FetchResult fetchFromGraphQl(String fullId, String token) {
        HttpURLConnection connection = null;
        try {
            byte[] payload = buildGraphQlPayload(fullId).getBytes(StandardCharsets.UTF_8);
            connection = Requester.openConnection(GQL_ENDPOINT);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            connection.setRequestProperty("Authorization", "Bearer " + token);
            connection.setRequestProperty("User-Agent", getUserAgent());
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("X-APOLLO-OPERATION-NAME", GQL_OPERATION_NAME);
            connection.setRequestProperty("X-APOLLO-OPERATION-ID", GQL_OPERATION_HASH);
            connection.setRequestProperty("X-Reddit-Direction", "graphql-go");

            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }

            final int code = connection.getResponseCode();
            if (code != Requester.HTTP_STATUS_CODE_SUCCESS) {
                Logger.printDebug(() -> "OneCardTopComment GQL HTTP " + code);
                return FetchResult.FAILED;
            }
            String body = readResponseBody(connection);
            return parseGraphQlResponse(body);
        } catch (IOException | JSONException ex) {
            Logger.printDebug(() -> "OneCardTopComment GQL error: " + ex.getClass().getSimpleName());
            return FetchResult.FAILED;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String buildGraphQlPayload(String fullId) throws JSONException {
        JSONObject variables = new JSONObject();
        variables.put("id", fullId);
        variables.put("sortType", "TOP");
        variables.put("maxDepth", 1);
        variables.put("count", FETCH_COMMENT_COUNT);
        variables.put("includeAwards", false);
        variables.put("includeCommentsHtmlField", false);
        variables.put("includeMuxedMp4s", false);
        variables.put("includePremiumAvatarTreatment", false);
        variables.put("includeConsistencyToken", false);
        variables.put("commentAnnotationTypes", new JSONArray());
        variables.put("skipPostInfoFragment", true);

        JSONObject persistedQuery = new JSONObject();
        persistedQuery.put("version", 1);
        persistedQuery.put("sha256Hash", GQL_OPERATION_HASH);

        JSONObject extensions = new JSONObject();
        extensions.put("persistedQuery", persistedQuery);

        JSONObject root = new JSONObject();
        root.put("operationName", GQL_OPERATION_NAME);
        root.put("variables", variables);
        root.put("extensions", extensions);
        return root.toString();
    }

    private static FetchResult fetchFromRest(String url, @Nullable String token) {
        HttpURLConnection connection = null;
        try {
            connection = Requester.openConnection(url);
            connection.setInstanceFollowRedirects(token == null);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", getUserAgent());
            connection.setRequestProperty("Accept", "application/json");
            if (token != null) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
            }

            final int code = connection.getResponseCode();
            if (code != Requester.HTTP_STATUS_CODE_SUCCESS) {
                Logger.printDebug(() -> "OneCardTopComment REST HTTP " + code);
                return FetchResult.FAILED;
            }
            String body = readResponseBody(connection);
            return parseRestResponse(body);
        } catch (IOException | JSONException ex) {
            Logger.printDebug(() -> "OneCardTopComment REST error: " + ex.getClass().getSimpleName());
            return FetchResult.FAILED;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readResponseBody(HttpURLConnection connection) throws IOException {
        try (InputStream in = connection.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream(4096)) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("Response too large");
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static FetchResult parseGraphQlResponse(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            return FetchResult.FAILED;
        }
        JSONObject post = data.optJSONObject("postInfoById");
        if (post == null) {
            return root.has("errors") ? FetchResult.FAILED : FetchResult.EMPTY;
        }
        JSONObject forest = post.optJSONObject("commentForest");
        if (forest == null) {
            return root.has("errors") ? FetchResult.FAILED : FetchResult.EMPTY;
        }
        JSONArray trees = forest.optJSONArray("trees");
        if (trees == null) {
            return root.has("errors") ? FetchResult.FAILED : FetchResult.EMPTY;
        }

        List<TopComment> found = new ArrayList<>(MAX_COMMENTS);
        boolean sawReply = false;
        for (int i = 0; i < trees.length(); i++) {
            JSONObject tree = trees.optJSONObject(i);
            if (tree == null) {
                continue;
            }
            if (tree.optInt("depth", 0) != 0) {
                sawReply = true;
                continue;
            }
            JSONObject node = tree.optJSONObject("node");
            if (node == null || !"Comment".equals(node.optString("__typename"))) {
                continue;
            }
            if (node.optBoolean("isStickied")
                    || node.optBoolean("isRemoved")
                    || node.optBoolean("isAdminTakedown")
                    || node.optBoolean("isCommercialCommunication")) {
                continue;
            }
            JSONObject authorInfo = node.optJSONObject("authorInfo");
            if (authorInfo == null || authorInfo.optBoolean("isBlocked")) {
                continue;
            }
            String author = optText(authorInfo, "name");
            JSONObject content = node.optJSONObject("content");
            if (content == null) {
                continue;
            }
            String rawBody = optText(content, "markdown");
            if (rawBody.isEmpty()) {
                rawBody = optText(content, "preview");
            }
            TopComment candidate = buildComment(
                    author, rawBody, node.optInt("score", 0), node.optBoolean("isScoreHidden"));
            if (candidate != null) {
                found.add(candidate);
                if (found.size() >= MAX_COMMENTS) {
                    break;
                }
            }
        }
        if (!found.isEmpty()) {
            return FetchResult.found(found);
        }
        JSONObject pageInfo = forest.optJSONObject("pageInfo");
        final boolean hasMore = pageInfo != null && pageInfo.optBoolean("hasNextPage");
        // If a stickied bot thread's replies filled the batch (or more pages exist), let the REST
        // fallback fetch top-level comments directly instead of caching an empty result.
        if ((sawReply || hasMore || root.has("errors")) && post.optInt("commentCount", 0) > 1) {
            return FetchResult.FAILED;
        }
        return FetchResult.EMPTY;
    }

    private static FetchResult parseRestResponse(String json) throws JSONException {
        JSONArray root = new JSONArray(json);
        if (root.length() < 2) {
            return FetchResult.FAILED;
        }
        JSONObject listing = root.optJSONObject(1);
        JSONObject data = listing != null ? listing.optJSONObject("data") : null;
        JSONArray children = data != null ? data.optJSONArray("children") : null;
        if (children == null) {
            return FetchResult.EMPTY;
        }

        List<TopComment> found = new ArrayList<>(MAX_COMMENTS);
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.optJSONObject(i);
            if (child == null || !"t1".equals(child.optString("kind"))) {
                continue;
            }
            JSONObject item = child.optJSONObject("data");
            if (item == null || item.optBoolean("stickied") || item.optInt("depth", 0) != 0) {
                continue;
            }
            TopComment candidate = buildComment(
                    optText(item, "author"),
                    optText(item, "body"),
                    item.optInt("score", 0),
                    item.optBoolean("score_hidden"));
            if (candidate != null) {
                found.add(candidate);
                if (found.size() >= MAX_COMMENTS) {
                    break;
                }
            }
        }
        return found.isEmpty() ? FetchResult.EMPTY : FetchResult.found(found);
    }

    private static String optText(JSONObject object, String key) {
        return object.isNull(key) ? "" : object.optString(key, "");
    }

    @Nullable
    private static TopComment buildComment(String author, String rawBody, int score, boolean scoreHidden) {
        if (!isUsableAuthor(author) || isRemovedText(rawBody)) {
            return null;
        }
        String trimmed = rawBody.length() > MAX_RAW_MARKDOWN_CHARS
                ? rawBody.substring(0, MAX_RAW_MARKDOWN_CHARS)
                : rawBody;
        String plain = ShowPostTextInFeedPatch.toPlainText(trimmed);
        if (isRemovedText(plain) || SPOILER_ONLY.equals(plain)) {
            return null;
        }
        return new TopComment(author.trim(), plain, score, scoreHidden);
    }

    static boolean isUsableAuthor(@Nullable String author) {
        if (author == null) {
            return false;
        }
        String trimmed = author.trim();
        return !trimmed.isEmpty()
                && !AUTO_MODERATOR.equalsIgnoreCase(trimmed)
                && !DELETED_MARKER.equalsIgnoreCase(trimmed)
                && !REMOVED_MARKER.equalsIgnoreCase(trimmed);
    }

    private static boolean isRemovedText(@Nullable String text) {
        if (text == null) {
            return true;
        }
        String trimmed = text.trim();
        return trimmed.isEmpty()
                || DELETED_MARKER.equalsIgnoreCase(trimmed)
                || REMOVED_MARKER.equalsIgnoreCase(trimmed);
    }

    @Nullable
    private static String getActiveBearerToken() {
        try {
            Session session = sessionRef.get();
            if (session == null || session.isTokenInvalid()) {
                return null;
            }
            String token = session.getToken();
            return token == null || token.isBlank() ? null : token;
        } catch (Exception ex) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static String getUserAgent() {
        String cached = cachedUserAgent;
        if (cached != null) {
            return cached;
        }
        String versionName = "2026.40.0";
        long versionCode = 2640091L;
        try {
            Context context = Utils.getContext();
            if (context != null) {
                PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                if (info.versionName != null && !info.versionName.isEmpty()) {
                    versionName = info.versionName;
                }
                versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        ? info.getLongVersionCode()
                        : info.versionCode;
            }
        } catch (Exception ignored) {
        }
        String agent = "Reddit/Version " + versionName + "/Build " + versionCode
                + "/Android " + Build.VERSION.RELEASE;
        cachedUserAgent = agent;
        return agent;
    }

    @Nullable
    static String normalizeFullId(@Nullable String postId) {
        if (postId == null || postId.isEmpty()) {
            return null;
        }
        return postId.startsWith(POST_ID_PREFIX) ? postId : POST_ID_PREFIX + postId;
    }

    static String formatScore(int score) {
        final boolean negative = score < 0;
        final long abs = Math.abs((long) score);
        final String formatted;
        if (abs < 1_000L) {
            formatted = Long.toString(abs);
        } else if (abs < 10_000L) {
            formatted = formatCompact(abs, 1_000L, "k");
        } else if (abs < 1_000_000L) {
            formatted = (abs / 1_000L) + "k";
        } else {
            formatted = formatCompact(abs, 1_000_000L, "m");
        }
        return negative ? "-" + formatted : formatted;
    }

    private static String formatCompact(long value, long unit, String suffix) {
        final long tenths = (value * 10L) / unit;
        final long whole = tenths / 10L;
        final long frac = tenths % 10L;
        return frac == 0L ? whole + suffix : whole + "." + frac + suffix;
    }

    // endregion

    // region Measuring & drawing.

    /**
     * Pure comment-card scaling math (kept free of Android Paint/Handler static initialization so
     * it can be verified directly in JVM tests).
     */
    static final class CommentMetrics {
        private CommentMetrics() {
        }

        static float computeCardScale(float feedWidthDp, float cardWidthDp) {
            if (feedWidthDp < LARGE_FEED_WIDTH_DP) {
                return 1f;
            }
            final float span = SCALE_CARD_WIDTH_MAX_DP - SCALE_CARD_WIDTH_MIN_DP;
            final float t = Math.max(0f, Math.min(1f, (cardWidthDp - SCALE_CARD_WIDTH_MIN_DP) / span));
            return LARGE_SCREEN_MIN_SCALE + (LARGE_SCREEN_MAX_SCALE - LARGE_SCREEN_MIN_SCALE) * t;
        }

        static float getMinCardHeightDp(float feedWidthDp, float cardWidthDp) {
            final float scale = computeCardScale(feedWidthDp, cardWidthDp);
            return MIN_CARD_HEIGHT_DP * (1f + (scale - 1f) * 0.5f);
        }

        static float computeEffectiveTextScale(float clampedFontScale, float cardScale) {
            return Math.min(MAX_EFFECTIVE_TEXT_SCALE, clampedFontScale * cardScale);
        }
    }

    /**
     * Scales comment card typography and padding smoothly on wide unfolded screens (such as a Z
     * Fold) while leaving folded cover screens and narrow panes at {@code 1.0f}.
     */
    static float computeCardScale(float feedWidthDp, float cardWidthDp) {
        return CommentMetrics.computeCardScale(feedWidthDp, cardWidthDp);
    }

    static float getMinCardHeightDp(float feedWidthDp, float cardWidthDp) {
        return CommentMetrics.getMinCardHeightDp(feedWidthDp, cardWidthDp);
    }

    /**
     * Estimates the vertical space (in dp, including {@code extraGapDp}) needed for 1 or 2
     * spacious top-comment cards so {@link OneCardFeedPatch.BalancedArrangement} can center the
     * post and its visible comments together.
     */
    static CommentPlan estimatePlanDp(List<TopComment> comments, float feedWidthDp,
                                      float cardWidthDp, float extraGapDp, float density) {
        if (comments.isEmpty() || density <= 0f || cardWidthDp < MIN_CARD_WIDTH_DP) {
            return CommentPlan.NONE;
        }
        final float cardScale = computeCardScale(feedWidthDp, cardWidthDp);
        configureTextSizes(density, cardScale);
        final float padHDp = PAD_HORIZONTAL_DP * cardScale;
        final int innerWidthPx = Math.round((cardWidthDp - padHDp * 2f) * density);
        if (innerWidthPx <= 0) {
            return CommentPlan.NONE;
        }

        final float chromePx = getCardChromeHeightPx(density, cardScale);
        final float minCardDp = getMinCardHeightDp(feedWidthDp, cardWidthDp);
        final StaticLayout singleLayout =
                buildBodyLayout(comments.get(0).body, innerWidthPx, MAX_BODY_LINES_SINGLE);
        final float h1SingleDp = Math.max(minCardDp, (chromePx + singleLayout.getHeight()) / density);
        final int oneCardDp = (int) Math.ceil(h1SingleDp + extraGapDp + PLAN_ROUNDING_CUSHION_DP);
        final int minOneCardDp = (int) Math.ceil(minCardDp + extraGapDp + PLAN_ROUNDING_CUSHION_DP);

        if (comments.size() < 2) {
            return new CommentPlan(oneCardDp, minOneCardDp, 0, 0);
        }

        final int minTwoCardDp = estimatePairDp(
                comments.get(0).body, comments.get(1).body,
                innerWidthPx, chromePx, MIN_BODY_LINES_PAIR, extraGapDp, density);
        final int twoCardDp = Math.max(minTwoCardDp, estimatePairDp(
                comments.get(0).body, comments.get(1).body,
                innerWidthPx, chromePx, MAX_BODY_LINES_PAIR, extraGapDp, density));
        return new CommentPlan(oneCardDp, minOneCardDp, twoCardDp, minTwoCardDp);
    }

    private static int estimatePairDp(String firstBody, String secondBody, int innerWidthPx,
                                      float chromePx, int maxLines, float extraGapDp, float density) {
        final float h1Dp = (chromePx + buildBodyLayout(firstBody, innerWidthPx, maxLines).getHeight()) / density;
        final float h2Dp = (chromePx + buildBodyLayout(secondBody, innerWidthPx, maxLines).getHeight()) / density;
        final float neededDp = h1Dp + GAP_BETWEEN_DP + h2Dp
                + TWO_CARD_EXTRA_BREATHING_DP + extraGapDp + PLAN_ROUNDING_CUSHION_DP;
        return (int) Math.ceil(neededDp);
    }

    /**
     * Draws 0, 1, or 2 top-comment cards inside {@code [left, availTop, right, availBottom]}.
     * A second card is only drawn when both fit comfortably with extra breathing room; otherwise
     * this falls back to a single card (or none if even one line cannot fit cleanly).
     */
    static void drawCards(Canvas canvas, float left, float availTop, float right, float availBottom,
                          float feedWidthPx, List<TopComment> comments,
                          int accentRgb, boolean isDark, float density) {
        final float width = right - left;
        final float availHeight = availBottom - availTop;
        if (comments.isEmpty()
                || density <= 0f
                || width < MIN_CARD_WIDTH_DP * density) {
            return;
        }

        final float feedWidthDp = feedWidthPx / density;
        final float cardWidthDp = width / density;
        final float cardScale = computeCardScale(feedWidthDp, cardWidthDp);
        if (availHeight < getMinCardHeightDp(feedWidthDp, cardWidthDp) * density) {
            return;
        }

        configureTextSizes(density, cardScale);
        final float padHPx = PAD_HORIZONTAL_DP * cardScale * density;
        final int innerWidthPx = Math.round(width - padHPx * 2f);
        final float chromePx = getCardChromeHeightPx(density, cardScale);
        final float maxBodyHeight = availHeight - chromePx;
        if (innerWidthPx <= 0 || maxBodyHeight <= 0f) {
            return;
        }

        if (comments.size() >= 2 && tryDrawPair(canvas, left, availTop, right, availHeight,
                innerWidthPx, chromePx, comments.get(0), comments.get(1),
                accentRgb, isDark, density, cardScale)) {
            return;
        }

        TopComment first = comments.get(0);
        StaticLayout bodyLayout = fitBodyLayout(first.body, innerWidthPx, maxBodyHeight);
        if (bodyLayout == null) {
            return;
        }

        final float cardHeight = chromePx + bodyLayout.getHeight();
        if (cardHeight > availHeight) {
            return;
        }

        final float settle = Math.min(MAX_TOP_SETTLE_DP * density, (availHeight - cardHeight) * 0.5f);
        final float top = availTop + Math.max(0f, settle);
        drawSingleCard(canvas, left, top, right, cardHeight, first, bodyLayout,
                true, accentRgb, isDark, density, cardScale);
    }

    private static boolean tryDrawPair(Canvas canvas, float left, float availTop, float right,
                                       float availHeight, int innerWidthPx, float chromePx,
                                       TopComment first, TopComment second,
                                       int accentRgb, boolean isDark, float density, float cardScale) {
        int lines1 = MIN_BODY_LINES_PAIR;
        int lines2 = MIN_BODY_LINES_PAIR;
        StaticLayout layout1 = buildBodyLayout(first.body, innerWidthPx, lines1);
        StaticLayout layout2 = buildBodyLayout(second.body, innerWidthPx, lines2);
        final float minBetween = GAP_BETWEEN_DP * density;
        final float breathing = TWO_CARD_EXTRA_BREATHING_DP * density;
        final float maxCardsHeight = availHeight - minBetween - breathing;
        if (chromePx * 2f + layout1.getHeight() + layout2.getHeight() > maxCardsHeight) {
            return false;
        }

        // Grow truncated comments one line at a time (alternating fairly) while spacious room stays.
        boolean grew = true;
        while (grew) {
            grew = false;
            StaticLayout grown1 = tryGrowLayout(first.body, layout1, lines1, innerWidthPx,
                    maxCardsHeight - chromePx * 2f - layout2.getHeight());
            if (grown1 != null) {
                layout1 = grown1;
                lines1++;
                grew = true;
            }
            StaticLayout grown2 = tryGrowLayout(second.body, layout2, lines2, innerWidthPx,
                    maxCardsHeight - chromePx * 2f - layout1.getHeight());
            if (grown2 != null) {
                layout2 = grown2;
                lines2++;
                grew = true;
            }
        }

        final float h1 = chromePx + layout1.getHeight();
        final float h2 = chromePx + layout2.getHeight();
        final float slack = availHeight - (h1 + minBetween + h2);
        final float between = Math.min(MAX_GAP_BETWEEN_DP * density, minBetween + slack * 0.25f);
        final float remaining = Math.max(0f, availHeight - (h1 + between + h2));
        final float settle = Math.min(MAX_TOP_SETTLE_DP * density, remaining * 0.5f);
        final float top1 = availTop + settle;
        final float top2 = top1 + h1 + between;

        drawSingleCard(canvas, left, top1, right, h1, first, layout1,
                true, accentRgb, isDark, density, cardScale);
        drawSingleCard(canvas, left, top2, right, h2, second, layout2,
                false, accentRgb, isDark, density, cardScale);
        return true;
    }

    @Nullable
    private static StaticLayout tryGrowLayout(String body, StaticLayout current, int currentLines,
                                              int innerWidthPx, float maxBodyHeightPx) {
        if (currentLines >= MAX_BODY_LINES_PAIR || !isTruncated(current)) {
            return null;
        }
        StaticLayout candidate = buildBodyLayout(body, innerWidthPx, currentLines + 1);
        return candidate.getHeight() <= maxBodyHeightPx ? candidate : null;
    }

    private static boolean isTruncated(StaticLayout layout) {
        final int lineCount = layout.getLineCount();
        return lineCount > 0 && layout.getEllipsisCount(lineCount - 1) > 0;
    }

    private static void drawSingleCard(Canvas canvas, float left, float top, float right,
                                       float cardHeight, TopComment comment, StaticLayout bodyLayout,
                                       boolean isPrimary, int accentRgb, boolean isDark,
                                       float density, float cardScale) {
        final float width = right - left;
        final float padH = PAD_HORIZONTAL_DP * cardScale * density;
        final float padV = PAD_VERTICAL_DP * cardScale * density;
        final float headerGap = HEADER_GAP_DP * cardScale * density;
        final float headerHeight = getHeaderHeightPx();

        CARD_RECT.set(left, top, right, top + cardHeight);
        final float cornerPx = Math.min(CORNER_DP * density, Math.min(width, cardHeight) * 0.5f);
        drawCardSurface(canvas, CARD_RECT, cornerPx, isPrimary, accentRgb, isDark, density);
        drawHeader(canvas, left + padH, top + padV, right - padH, headerHeight,
                comment, isPrimary, accentRgb, isDark, density, cardScale);

        BODY_PAINT.setColor(isDark ? 0xE6FFFFFF : 0xE614161A);
        final int saved = canvas.save();
        canvas.translate(left + padH, top + padV + headerHeight + headerGap);
        try {
            bodyLayout.draw(canvas);
        } finally {
            canvas.restoreToCount(saved);
        }
    }

    private static float getCardChromeHeightPx(float density, float cardScale) {
        return (PAD_VERTICAL_DP * 2f + HEADER_GAP_DP) * cardScale * density + getHeaderHeightPx();
    }

    @Nullable
    private static StaticLayout fitBodyLayout(String body, int widthPx, float maxHeightPx) {
        Paint.FontMetrics fm = BODY_PAINT.getFontMetrics();
        final float lineHeight = Math.max(1f, (fm.descent - fm.ascent) * BODY_LINE_MULTIPLIER);
        int maxLines = Math.min(MAX_BODY_LINES_SINGLE, (int) Math.floor(maxHeightPx / lineHeight) + 1);
        while (maxLines >= 1) {
            StaticLayout layout = buildBodyLayout(body, widthPx, maxLines);
            if (layout.getHeight() <= maxHeightPx) {
                return layout;
            }
            maxLines--;
        }
        return null;
    }

    private static StaticLayout buildBodyLayout(String body, int widthPx, int maxLines) {
        return StaticLayout.Builder.obtain(body, 0, body.length(), BODY_PAINT, widthPx)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, BODY_LINE_MULTIPLIER)
                .setIncludePad(false)
                .setMaxLines(maxLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    private static void drawCardSurface(Canvas canvas, RectF rect, float cornerPx,
                                        boolean isPrimary, int accentRgb, boolean isDark, float density) {
        FILL_PAINT.setColor(isDark ? 0xFF000000 : 0xFFF4F5F7);
        canvas.drawRoundRect(rect, cornerPx, cornerPx, FILL_PAINT);

        // Softer diagonal glass rim than the main hero card so the post remains the focus,
        // and slightly subtler again on the second comment card.
        final float strokePx = RIM_WIDTH_DP * density;
        final float half = strokePx * 0.5f;
        final float l = rect.left + half;
        final float t = rect.top + half;
        final float r = rect.right - half;
        final float b = rect.bottom - half;
        final int rimRgb = accentRgb & 0x00FFFFFF;
        final int neutral = isDark ? 0x00FFFFFF : 0x00000000;

        RIM_COLORS[0] = (Math.round(255f * (isPrimary ? 0.40f : 0.28f)) << 24) | rimRgb;
        RIM_COLORS[1] = (Math.round(255f * (isPrimary ? 0.12f : 0.10f)) << 24) | neutral;
        RIM_COLORS[2] = (Math.round(255f * (isPrimary ? 0.06f : 0.05f)) << 24) | neutral;
        RIM_COLORS[3] = (Math.round(255f * (isPrimary ? 0.24f : 0.16f)) << 24) | rimRgb;

        RIM_PAINT.setStrokeWidth(strokePx);
        RIM_PAINT.setShader(new LinearGradient(l, t, r, b, RIM_COLORS, RIM_STOPS, Shader.TileMode.CLAMP));
        try {
            final float innerCorner = Math.max(0f, cornerPx - half);
            canvas.drawRoundRect(l, t, r, b, innerCorner, innerCorner, RIM_PAINT);
        } finally {
            RIM_PAINT.setShader(null);
        }
    }

    private static void drawHeader(Canvas canvas, float left, float top, float right, float height,
                                   TopComment comment, boolean showTopLabel,
                                   int accentRgb, boolean isDark, float density, float cardScale) {
        final float centerY = top + height * 0.5f;
        final float barW = ACCENT_BAR_WIDTH_DP * density;
        final float barH = ACCENT_BAR_HEIGHT_DP * cardScale * density;
        ACCENT_RECT.set(left, centerY - barH * 0.5f, left + barW, centerY + barH * 0.5f);
        final int accentAlpha = showTopLabel ? 0xCC : 0x88;
        ACCENT_PAINT.setColor((accentAlpha << 24) | (accentRgb & 0x00FFFFFF));
        canvas.drawRoundRect(ACCENT_RECT, barW * 0.5f, barW * 0.5f, ACCENT_PAINT);

        float rightLimit = right;
        if (!comment.scoreHidden) {
            String scoreText = "▲ " + formatScore(comment.score);
            SCORE_PAINT.setColor(isDark ? 0x99FFFFFF : 0x9914161A);
            final float scoreWidth = SCORE_PAINT.measureText(scoreText);
            final float scoreBaseline = baselineForCenter(SCORE_PAINT, centerY);
            canvas.drawText(scoreText, right - scoreWidth, scoreBaseline, SCORE_PAINT);
            rightLimit = right - scoreWidth - SCORE_GAP_DP * density;
        }

        float x = left + barW + ACCENT_BAR_GAP_DP * cardScale * density;
        boolean drewLabel = false;
        if (showTopLabel) {
            String label = str("morphe_one_card_top_comment").toUpperCase(Locale.getDefault());
            LABEL_PAINT.setColor(isDark ? 0x8CFFFFFF : 0x8C14161A);
            final float labelWidth = LABEL_PAINT.measureText(label);
            if (x + labelWidth <= rightLimit) {
                canvas.drawText(label, x, baselineForCenter(LABEL_PAINT, centerY), LABEL_PAINT);
                x += labelWidth;
                drewLabel = true;
            }
        }

        final float authorAvail = rightLimit - x;
        if (authorAvail > 24f * density) {
            AUTHOR_PAINT.setColor(isDark ? 0xCCFFFFFF : 0xCC14161A);
            String authorText = (drewLabel ? "  ·  u/" : "u/") + comment.author;
            CharSequence fitted = TextUtils.ellipsize(
                    authorText, AUTHOR_PAINT, authorAvail, TextUtils.TruncateAt.END);
            canvas.drawText(fitted, 0, fitted.length(), x,
                    baselineForCenter(AUTHOR_PAINT, centerY), AUTHOR_PAINT);
        }
    }

    private static void configureTextSizes(float density, float cardScale) {
        final float effectiveScale = CommentMetrics.computeEffectiveTextScale(getClampedFontScale(), cardScale);
        final float scaled = density * effectiveScale;
        LABEL_PAINT.setTextSize(LABEL_TEXT_SP * scaled);
        AUTHOR_PAINT.setTextSize(AUTHOR_TEXT_SP * scaled);
        SCORE_PAINT.setTextSize(SCORE_TEXT_SP * scaled);
        BODY_PAINT.setTextSize(BODY_TEXT_SP * scaled);
    }

    private static float getClampedFontScale() {
        try {
            Context context = Utils.getContext();
            if (context != null) {
                float scale = context.getResources().getConfiguration().fontScale;
                if (scale > 0f) {
                    return Math.max(0.85f, Math.min(1.35f, scale));
                }
            }
        } catch (Exception ignored) {
        }
        return 1f;
    }

    private static float getHeaderHeightPx() {
        Paint.FontMetrics fm = AUTHOR_PAINT.getFontMetrics();
        return Math.max(1f, fm.descent - fm.ascent);
    }

    private static float baselineForCenter(Paint paint, float centerY) {
        Paint.FontMetrics fm = paint.getFontMetrics();
        return centerY - (fm.ascent + fm.descent) * 0.5f;
    }

    // endregion
}
