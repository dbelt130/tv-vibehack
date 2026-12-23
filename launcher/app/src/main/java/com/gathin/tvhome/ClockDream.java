package com.gathin.tvhome;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.service.dreams.DreamService;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;

/**
 * Screensaver: the launcher's thin clock and date on black, over a slow ambient glow, with the
 * weather and the team's next game top right and rotating headlines in the lower middle.
 * Every minute the clock drifts to a new spot, the glow shifts colour and the fixed panels nudge a
 * few pixels, so nothing burns in. Feeds are fetched when the screensaver starts (so the first one
 * of the morning has fresh headlines) and every 30 minutes while it runs; never in the background.
 */
public class ClockDream extends DreamService {

    private static final String TAG = "ClockDream";
    private static final long MOVE_MS = 60_000L;
    private static final long HEADLINE_MS = 12_000L;
    private static final long REFRESH_MS = 30 * 60_000L;
    /** A cached result younger than this is shown without fetching again on start. */
    private static final long FRESH_MS = 10 * 60_000L;
    private static final int MAX_HEADLINES = 6;
    /** Deep, low-brightness glow colours; the glow is drawn at partial alpha on black. */
    private static final int[] PALETTE = {0xFF2B5CFF, 0xFF00A39A, 0xFF8A3FFC, 0xFFE0661B, 0xFFD6336C};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Random random = new Random();
    private View content;
    private View corner;
    private View news;
    private TextView headline;
    private GradientDrawable glow;
    private int colorIndex;
    private int glowColor;
    private SharedPreferences cache;
    private List<String> headlines = new ArrayList<>();
    private int headlineIndex;
    private volatile boolean running;
    private Thread fetcher;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            moveClock();
            shiftGlow();
            nudge(corner);
            nudge(news);
            handler.postDelayed(this, MOVE_MS);
        }
    };

    private final Runnable nextHeadline = new Runnable() {
        @Override
        public void run() {
            if (headlines.size() > 1) {
                headlineIndex = (headlineIndex + 1) % headlines.size();
                headline.animate().alpha(0f).setDuration(500).withEndAction(() -> {
                    headline.setText(headlines.get(headlineIndex));
                    headline.animate().alpha(1f).setDuration(700).start();
                }).start();
            }
            handler.postDelayed(this, HEADLINE_MS);
        }
    };

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            fetchFeeds();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    @Override
    public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);   // any key wakes the TV back to where it was
        setFullscreen(true);
        setScreenBright(false);
        setContentView(R.layout.dream_clock);

        content = findViewById(R.id.dreamContent);
        corner = findViewById(R.id.dreamCorner);
        news = findViewById(R.id.newsBox);
        headline = findViewById(R.id.newsHeadline);
        View ambient = findViewById(R.id.dreamAmbient);
        glow = new GradientDrawable();
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        ambient.setBackground(glow);
        ambient.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                glow.setGradientRadius((r - l) * 0.55f));
        colorIndex = random.nextInt(PALETTE.length);
        setGlow(PALETTE[colorIndex]);

        ((TextView) findViewById(R.id.weatherPlace)).setText(getString(R.string.weather_place));
        ((TextView) findViewById(R.id.newsLabel)).setText(getString(R.string.news_label));
        cache = getSharedPreferences("dream_feeds", MODE_PRIVATE);
        showCached();
    }

    @Override
    public void onDreamingStarted() {
        super.onDreamingStarted();
        running = true;
        content.setAlpha(0f);
        content.post(() -> {
            placeClock();
            content.animate().alpha(1f).setDuration(1200).start();
        });
        handler.postDelayed(tick, MOVE_MS);
        handler.postDelayed(nextHeadline, HEADLINE_MS);
        long age = System.currentTimeMillis() - cache.getLong("fetched", 0);
        handler.postDelayed(refresh, age < FRESH_MS ? REFRESH_MS - age : 0);
    }

    @Override
    public void onDreamingStopped() {
        stop();
        super.onDreamingStopped();
    }

    @Override
    public void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    private void stop() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (fetcher != null) fetcher.interrupt();
    }

    // ---- Feeds -------------------------------------------------------------------------------

    /** Fetches all three feeds on one short-lived thread; each feed fails on its own. */
    private void fetchFeeds() {
        if (fetcher != null && fetcher.isAlive()) return;
        Resources res = getResources();
        String weatherUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + res.getString(R.string.weather_latitude)
                + "&longitude=" + res.getString(R.string.weather_longitude)
                + "&current=temperature_2m,weather_code&daily=temperature_2m_max,temperature_2m_min"
                + "&temperature_unit=" + res.getString(R.string.weather_units) + "&timezone=auto&forecast_days=1";
        String teamId = res.getString(R.string.team_id);
        String teamName = res.getString(R.string.team_name);
        String scheduleUrl = "https://site.api.espn.com/apis/site/v2/sports/" + res.getString(R.string.team_sport)
                + "/teams/" + teamId + "/schedule";
        String newsUrl = res.getString(R.string.news_feed);

        fetcher = new Thread(() -> {
            SharedPreferences.Editor out = cache.edit();
            boolean any = false;
            try {
                String[] w = DreamFeeds.parseWeather(DreamFeeds.fetch(weatherUrl));
                out.putString("weather_temp", w[0]).putString("weather_detail", w[1]);
                any = true;
            } catch (Exception e) {
                Log.w(TAG, "weather: " + e);
            }
            if (!teamId.isEmpty()) {
                try {
                    DreamFeeds.Game g = DreamFeeds.parseNextGame(DreamFeeds.fetch(scheduleUrl), teamId, teamName,
                            System.currentTimeMillis(), TimeZone.getDefault(), Locale.getDefault());
                    out.putBoolean("game_live", g != null && g.live)
                            .putString("game_matchup", g != null ? g.matchup : "")
                            .putString("game_detail", g != null ? g.detail : "");
                    any = true;
                } catch (Exception e) {
                    Log.w(TAG, "schedule: " + e);
                }
            }
            if (!newsUrl.isEmpty()) {
                try {
                    List<String> h = DreamFeeds.parseHeadlines(DreamFeeds.fetch(newsUrl), MAX_HEADLINES);
                    if (!h.isEmpty()) {
                        out.putString("headlines", TextUtils.join("\n", h));
                        any = true;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "news: " + e);
                }
            }
            if (any) out.putLong("fetched", System.currentTimeMillis());
            out.apply();
            handler.post(() -> {
                if (running) showCached();
            });
        }, "dream-feeds");
        fetcher.setPriority(Thread.MIN_PRIORITY);
        fetcher.start();
    }

    /** Shows whatever the last fetch stored; panels with nothing to show stay hidden. */
    private void showCached() {
        String temp = cache.getString("weather_temp", "");
        boolean hasWeather = !temp.isEmpty();
        if (hasWeather) {
            ((TextView) findViewById(R.id.weatherTemp)).setText(temp);
            ((TextView) findViewById(R.id.weatherDetail)).setText(cache.getString("weather_detail", ""));
        }
        findViewById(R.id.weatherBox).setVisibility(hasWeather ? View.VISIBLE : View.GONE);

        String matchup = cache.getString("game_matchup", "");
        boolean hasGame = !matchup.isEmpty() && !getString(R.string.team_id).isEmpty();
        if (hasGame) {
            boolean live = cache.getBoolean("game_live", false);
            ((TextView) findViewById(R.id.gameLabel)).setText(
                    getString(R.string.team_label) + "  \u00b7  " + getString(live ? R.string.live_now : R.string.next_game));
            ((TextView) findViewById(R.id.gameMatchup)).setText(matchup);
            ((TextView) findViewById(R.id.gameDetail)).setText(cache.getString("game_detail", ""));
        }
        findViewById(R.id.gameBox).setVisibility(hasGame ? View.VISIBLE : View.GONE);
        findViewById(R.id.cornerDivider).setVisibility(hasWeather && hasGame ? View.VISIBLE : View.GONE);

        String joined = cache.getString("headlines", "");
        List<String> fresh = joined.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(joined.split("\n")));
        if (!fresh.equals(headlines)) {
            headlines = fresh;
            headlineIndex = 0;
            if (!headlines.isEmpty()) headline.setText(headlines.get(0));
        }
        news.setVisibility(headlines.isEmpty() ? View.GONE : View.VISIBLE);
        // The panels changed size, so keep the clock clear of them.
        if (running) content.post(this::placeClock);
    }

    // ---- Motion ------------------------------------------------------------------------------

    private void moveClock() {
        content.animate().alpha(0f).setDuration(900).withEndAction(() -> {
            placeClock();
            content.animate().alpha(1f).setDuration(1200).start();
        }).start();
    }

    /**
     * A random spot that keeps the whole clock on screen and clear of the corner and news panels,
     * with the glow centred behind it.
     */
    private void placeClock() {
        View parent = (View) content.getParent();
        int w = parent.getWidth(), h = parent.getHeight();
        int cw = content.getWidth(), ch = content.getHeight();
        int gap = Math.round(24 * getResources().getDisplayMetrics().density);
        int top = 0, bottom = h;
        if (news.getVisibility() == View.VISIBLE) bottom = news.getTop() - gap;
        int right = w;
        if (corner.getVisibility() == View.VISIBLE && corner.getWidth() > 0) {
            // Either sit left of the corner panel or wholly below it, whichever leaves more room.
            int leftRoom = corner.getLeft() - gap - cw;
            int belowTop = corner.getBottom() + gap;
            if (bottom - belowTop >= ch && (leftRoom <= 0 || random.nextBoolean())) top = belowTop;
            else right = corner.getLeft() - gap;
        }
        int maxX = Math.max(0, right - cw);
        int minY = Math.min(top, Math.max(0, bottom - ch));
        int maxY = Math.max(minY, bottom - ch);
        float x = maxX * (0.1f + 0.8f * random.nextFloat());
        float y = minY + (maxY - minY) * (0.1f + 0.8f * random.nextFloat());
        content.setX(x);
        content.setY(y);
        if (w > 0 && h > 0) {
            glow.setGradientCenter((x + cw / 2f) / w, (y + ch / 2f) / h);
        }
    }

    /** Shifts a fixed panel a few pixels so its text does not sit in one place all night. */
    private void nudge(View v) {
        float range = 6 * getResources().getDisplayMetrics().density;
        v.animate().translationX((random.nextFloat() * 2 - 1) * range)
                .translationY((random.nextFloat() * 2 - 1) * range).setDuration(2000).start();
    }

    private void shiftGlow() {
        int from = glowColor;
        colorIndex = (colorIndex + 1) % PALETTE.length;
        ValueAnimator anim = ValueAnimator.ofObject(new ArgbEvaluator(), from, PALETTE[colorIndex]);
        anim.setDuration(8000);
        anim.addUpdateListener(a -> setGlow((int) a.getAnimatedValue()));
        anim.start();
    }

    private void setGlow(int color) {
        glowColor = color;
        int c = color & 0x00FFFFFF;
        glow.setColors(new int[]{0x40000000 | c, 0x14000000 | c, 0x00000000 | c});
    }
}
