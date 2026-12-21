import javax.swing.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Cassandra - a news-driven forecaster.
 *
 * Each run, Cassandra reads headlines from RSS feeds, finds the leading stories, and then:
 *   1. fits a trend to each story's share of coverage since it first appeared and projects it forward;
 *   2. issues explicit, dated, falsifiable predictions with probabilities for the top 3 stories;
 *   3. writes a plain-English scenario of the likely consequences;
 *   4. grades every earlier prediction that has now fallen due, reports her track record
 *      (hit rate and Brier score), and uses that record to recalibrate future probabilities.
 *
 * Nobody can see the future. What Cassandra can do is commit to testable claims, keep score,
 * and correct her own over- or under-confidence over time. Run her daily (e.g. via cron) so
 * her history and track record accumulate.
 *
 * Requires Java 16+. No external libraries.
 *
 *
 * Options:  --demo          offline synthetic headlines (data in ./cassandra-demo-data)
 *           --data=DIR      where history/predictions are kept (default ./cassandra-data)
 *           --no-log        analyse only; do not read or write any saved state
 *           --asof=DATE     pretend today is DATE (yyyy-mm-dd); for demos and backtests only
 *           --report        accuracy report from saved predictions: skill against a base-rate forecaster,
 *                           reliability table and weekly Brier scores. Fetches nothing.
 *           --gui           open the desktop window (Accuracy tab). Reads saved state only; fetches nothing.
 *           --help
 */
public class Cassandra {

    // ------------------------------------------------------------------ config

    static final List<String> DEFAULT_FEEDS = List.of(
            "https://feeds.bbci.co.uk/news/world/rss.xml",
            "https://feeds.bbci.co.uk/news/business/rss.xml",
            "https://feeds.bbci.co.uk/news/technology/rss.xml",
            "https://www.theguardian.com/world/rss",
            "https://www.theguardian.com/business/rss",
            "https://www.theguardian.com/technology/rss");

    static final int WRAP = 90;

    // Settings: these defaults apply unless the data folder's cassandra.properties says otherwise
    // (see Settings and loadSettings). The window's Settings tab edits that file.
    static int MIN_ARTICLES = 8;               // fewer headlines than this and a run stops without saving
    static int HISTORY_DAYS = 14;              // how far back the trend fit looks
    static int MIN_FOR_CALIBRATION = 5;        // graded results her first guess is worth (see fromBaseRate)
    static int GRACE_DAYS = 2;                 // a prediction not graded within this window is void
    static int PREDICTED_STORIES = 3;          // how many of the leading stories get predictions
    static double RANK_PENALTY = 0.07;         // TOP5 prior is lowered by this much per rank below #1
    static final LocalDate DEMO_START = LocalDate.of(2026, 10, 1); // day 0 of the demo storyline

    static Instant NOW = Instant.now();
    static LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

    enum Domain { CONFLICT, ECONOMY, TECH, POLITICS, CLIMATE, HEALTH, GENERAL }

    enum Tone { NEGATIVE, MIXED, POSITIVE }

    // ------------------------------------------------------------------ data

    /** One headline. link is the article's web address from the feed, or "" when there is none (e.g. demo data). */
    record Article(String source, String title, String body, Instant published, String link) {}

    record Doc(Article article, List<String> tokens, Set<String> terms, Set<String> titleTerms) {}

    /** One line of saved history: how a story stood on a given date. */
    record HistRow(LocalDate date, String term, int rank, int count, int total, double net) {
        double share() { return total == 0 ? 0 : (double) count / total; }
    }

    /**
     * One prediction. outcome: PENDING, TRUE, FALSE, VOID (could not be graded). pRaw is her first guess (the
     * hand-set prior); p is the probability issued. features records the evidence it was made on, as
     * name=value pairs separated by ';' (r rank, m momentum, t trend, s tone strength, b the type's base rate);
     * it is empty for predictions made before Cassandra recorded evidence.
     */
    record Pred(String id, LocalDate made, LocalDate due, String term, String label, String kind,
                String param, double pRaw, double p, String outcome, String resolved, String features) {
        Pred with(String newOutcome, String when) {
            return new Pred(id, made, due, term, label, kind, param, pRaw, p, newOutcome, when, features);
        }
        /** The value of one evidence feature, or null if it wasn't recorded. */
        String feature(String name) {
            for (String kv : features.split(";")) if (kv.startsWith(name + "=")) return kv.substring(name.length() + 1);
            return null;
        }
        boolean graded() { return outcome.equals("TRUE") || outcome.equals("FALSE"); }
        int days() { return (int) ChronoUnit.DAYS.between(made, due); }
        String key() { return kind + "@" + days(); }
    }

    record Stat(int n, int hits, double meanRaw, double brier) {}

    record Forecast(int n, double slope, double fittedToday, double sd, double xbar, double sxx) {
        double at(double h) { return fittedToday + slope * h; }
        double predSd(double h) {
            double d = h - xbar;
            return sd * Math.sqrt(1 + 1.0 / n + d * d / sxx);
        }
    }

    /**
     * One of today's leading stories, fully measured.
     * firstSeen: earliest earlier run (within the look-back window) on which the story was in the top 10,
     * or null if it is new today. points: number of daily observations the trend fit can use.
     */
    record Story(int rank, String term, List<Doc> docs, String label, double net, Tone tone,
                 String momentum, double share, LocalDate firstSeen, int points, Forecast fc,
                 double shareBefore, boolean topic) {}   // shareBefore: average share over the momentum window,
                                                         // NaN if no runs; topic: a perennial topic (isTopic)

    /** Today's picture of the news, used both to make and to grade predictions. */
    static class Snapshot {
        final Map<String, List<Doc>> index;
        final List<String> reps;
        final int total;

        Snapshot(Map<String, List<Doc>> index, List<String> reps, int total) {
            this.index = index; this.reps = reps; this.total = total;
        }

        double share(String term) {
            return total == 0 ? 0 : index.getOrDefault(term, List.of()).size() / (double) total;
        }

        boolean inTop5(String term) {
            List<Doc> mine = index.getOrDefault(term, List.of());
            if (mine.isEmpty()) return false;
            for (int i = 0; i < Math.min(5, reps.size()); i++) {
                String r = reps.get(i);
                if (r.equals(term) || overlap(mine, index.get(r)) > 0.6) return true;
            }
            return false;
        }

        OptionalDouble net(String term) {
            List<Doc> ds = index.getOrDefault(term, List.of());
            if (ds.size() < 3) return OptionalDouble.empty();
            return OptionalDouble.of(ds.stream().mapToInt(Cassandra::netSentiment).average().orElse(0));
        }
    }

    /** stem -> (surface form -> count), so we can print readable words. */
    static final Map<String, Map<String, Integer>> FORMS = new HashMap<>();

    // ------------------------------------------------------------------ vocab

    static final Set<String> STOP = setOf("""
            the and for are but not you all any can had her was one our out has have been from this that with they
            will would could should their there what when where which while who whom whose why how about after again
            against also because before being between both did does doing down during each few further here into
            just more most other over own same some such than then these those through under until very were your
            says said say continue new news year years day days week weeks today latest live first last may might must now
            people one two three still back off get gets got take takes make makes made see seen like told way
            report reports reported video watch analysis opinion editorial per cent amid among set uk us
            bbc guardian its his him she he we me my is it in on at to of a an as be by do if or so no go am""");

    static final Set<String> NEG = stemSet("""
            attack kill killed death dead crisis war fear threat warn warning collapse crash fall fell drop loss
            ban fail failure accuse accused charge protest violence strike damage risk worst concern hit decline
            slump cut cuts fire shortage conflict unrest hack breach scandal fine lawsuit sue sanction tension
            escalate""");

    static final Set<String> POS = stemSet("""
            win won deal agree agreement growth rise boost recover recovery record success hope peace ceasefire
            breakthrough support launch improve gain approve relief praise celebrate save invest investment
            surge rally cooperation""");

    static final Map<Domain, Set<String>> LEX = new EnumMap<>(Domain.class);
    static {
        LEX.put(Domain.CONFLICT, stemSet("""
                war attack military troop missile ceasefire strike army killed bomb hostage defence defense drone
                invasion soldier rebel militia gaza israel ukraine russia border security weapons"""));
        LEX.put(Domain.ECONOMY, stemSet("""
                economy economic inflation rates bank market stocks price trade tariff jobs growth recession debt
                budget tax shares oil energy business cost pound dollar sales firm profit supply wages"""));
        LEX.put(Domain.TECH, stemSet("""
                ai tech technology google apple microsoft meta software data cyber hack chip openai robot app
                online digital algorithm social internet startup model cloud"""));
        LEX.put(Domain.POLITICS, stemSet("""
                election government minister prime president vote party parliament labour conservative trump
                policy law court mps senate congress campaign leader coalition referendum"""));
        LEX.put(Domain.CLIMATE, stemSet("""
                climate weather flood storm heat wildfire emissions carbon drought hurricane temperature
                environment renewable green warming"""));
        LEX.put(Domain.HEALTH, stemSet("""
                health nhs hospital virus vaccine disease cancer doctors patients drug outbreak medical covid
                care mental clinic"""));
    }

    static Set<String> setOf(String words) {
        return Arrays.stream(words.replace("\"", " ").split("\\s+"))
                .filter(s -> !s.isBlank()).collect(Collectors.toSet());
    }

    static Set<String> stemSet(String words) {
        return setOf(words).stream().map(Cassandra::stem).collect(Collectors.toSet());
    }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws IOException {
        boolean demo = false, log = true;
        String dataArg = null, replayArg = null, publishArg = null, siteUrl = REPO_URL;
        boolean asof = false, accuracy = false, gui = false, publishOnly = false;
        List<String> feeds = new ArrayList<>();

        for (String a : args) {
            if (a.equals("--selftest")) System.exit(selfTest() == 0 ? 0 : 1);
            else if (a.equals("--demo")) demo = true;
            else if (a.startsWith("--publish=")) publishArg = a.substring(10);
            else if (a.startsWith("--publish-only=")) { publishArg = a.substring(15); publishOnly = true; }
            else if (a.startsWith("--site-url=")) siteUrl = a.substring(11);
            else if (a.startsWith("--replay=")) replayArg = a.substring(9);
            else if (a.equals("--report")) accuracy = true;
            else if (a.equals("--gui")) gui = true;
            else if (a.equals("--no-log")) log = false;
            else if (a.startsWith("--data=")) dataArg = a.substring(7);
            else if (a.startsWith("--asof=")) {
                TODAY = LocalDate.parse(a.substring(7));
                NOW = TODAY.atTime(12, 0).toInstant(ZoneOffset.UTC);
                asof = true;
            } else if (a.equals("--help") || a.equals("-h")) { usage(); return; }
            else feeds.add(a);
        }
        if (replayArg != null) {
            replayCommand(Paths.get(replayArg), dataArg == null ? null : Paths.get(dataArg));
            return;
        }
        if (asof && !demo)
            System.out.println("Warning: --asof is meant for --demo/backtests; live headlines are dated in real time.\n");

        Path dir = Paths.get(dataArg != null ? dataArg : demo ? "cassandra-demo-data" : "cassandra-data");
        if (gui) { Gui.open(dir, demo); return; }
        Settings settings = loadSettings(dir);   // the folder's cassandra.properties, or the defaults
        settings.apply();
        if (accuracy) { accuracyReport(dir); return; }
        if (publishOnly) { publish(dir, Paths.get(publishArg), demo, siteUrl); return; }
        List<Article> articles;

        if (demo) {
            articles = demoArticles();
            System.out.println("[demo mode: synthetic headlines, not real news]\n");
        } else {
            articles = fetchAll(feeds.isEmpty() ? settings.feeds() : feeds);   // command-line feeds win
        }

        articles = dedupe(articles);
        if (articles.size() < MIN_ARTICLES) {
            System.out.println("Only " + articles.size() + " articles available - not enough signal to say "
                    + "anything meaningful. Check your network connection or feed URLs.");
        } else {
            report(articles, dir, log);
        }
        if (publishArg != null) {   // publish what is saved, even if today's run could not go ahead
            System.out.println();
            publish(dir, Paths.get(publishArg), demo, siteUrl);
        }
    }

    static void usage() {
        System.out.println("""
                Cassandra - news-driven forecaster
                  java Cassandra [options] [feed-url ...]
                  --demo          offline synthetic headlines (uses ./cassandra-demo-data)
                  --data=DIR      directory for history.tsv and predictions.tsv (default ./cassandra-data)
                  --no-log        analyse only; do not read or write saved state
                  --asof=DATE     pretend today is DATE (yyyy-mm-dd); demos and backtests only
                  --report        print an accuracy report from saved predictions (no feeds are fetched)
                  --gui           open the desktop window (use with --data=DIR or --demo to pick the data)
                  --replay=DIR    re-run Cassandra over DIR's archived headlines into a fresh folder
                                  (--data=OUT, default DIR-replay), then report its accuracy
                  --publish=SITE  after the run, write a static website (index.html, feed.xml,
                                  predictions.csv, predictions.sha256) into SITE
                  --publish-only=SITE   write the website from saved results, without running
                  --site-url=URL  the published site's address, used as the RSS feed's link
                  --selftest      run the built-in checks (offline, in temporary folders) and exit
                                  with status 0 if all pass, 1 if any fail
                """);
    }

    // ------------------------------------------------------------------ fetching

    /** Fetch every feed, reporting each one, and return all their headlines (duplicates included). */
    static List<Article> fetchAll(List<String> feeds) {
        List<Article> articles = new ArrayList<>();
        for (String url : feeds) {
            try {
                List<Article> got = fetchFeed(url);
                System.out.printf("Fetched %2d items from %s%n", got.size(), url);
                articles.addAll(got);
            } catch (Exception e) {
                System.out.printf("Could not read %s (%s)%n", url, e.getMessage());
            }
        }
        System.out.println();
        return articles;
    }

    static List<Article> fetchFeed(String url) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "Cassandra News Forecaster - https://github.com/RDMachinery/Cassandra")
                .GET().build();
        HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new RuntimeException("HTTP " + resp.statusCode());
        return parseFeed(resp.body(), URI.create(url).getHost().replaceFirst("^(www|feeds)\\.", ""));
    }

    /** Turn an RSS 2.0 document into articles from the given source. */
    static List<Article> parseFeed(byte[] xml, String host) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); // block XXE
        javax.xml.parsers.DocumentBuilder db = f.newDocumentBuilder();
        db.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());   // report bad feeds by exception, not on stderr
        Document doc = db.parse(new ByteArrayInputStream(xml));

        List<Article> out = new ArrayList<>();
        NodeList items = doc.getElementsByTagName("item");
        for (int i = 0; i < items.getLength(); i++) {
            Element item = (Element) items.item(i);
            String title = clean(childText(item, "title"));
            String body = clean(childText(item, "description"));
            if (title.isBlank()) continue;
            out.add(new Article(host, title, body, parseDate(childText(item, "pubDate")),
                    childText(item, "link").trim()));
        }
        return out;
    }

    static String childText(Element parent, String tag) {
        NodeList nl = parent.getElementsByTagName(tag);
        return nl.getLength() == 0 ? "" : nl.item(0).getTextContent();
    }

    /** Feed boilerplate such as "Continue reading..." that would otherwise swamp the real headlines. */
    static final String BOILERPLATE = "(?i)\\b(continue|keep)\\s+reading\\b[.\\u2026\\s]*"
            + "|(?i)\\bread\\s+(more|the full (story|article))\\b[.\\u2026\\s]*";

    /**
     * Newsletter and app promotions inside article summaries, added in 2.2. Live feeds carried these on
     * dozens of Guardian items a day ("Get our breaking news email, free app or daily news podcast",
     * "Don't get Pushing Buttons delivered to your inbox? Sign up here"), and "sign up" became Cassandra's
     * most frequent "story". The archive keeps headlines as fetched, so analyse() removes these too:
     * replays of older archives get the same treatment as new runs.
     */
    static final String PROMOS = "(?i)\\bget our [^.?!]{0,60}?email\\s*,?\\s*free app or daily news podcast"
            + "|(?i)\\bdon[\u2019']?t get [^?]{0,80}?delivered to your inbox\\?\\s*sign up here\\b"
            + "|(?i)\\bsign up (for|to) [^.?!]{0,100}?\\b(newsletter|email|it)( here)?\\b"
            + "|(?i)\\bsign up here\\b";

    static String clean(String s) {
        return s.replaceAll("<[^>]*>", " ").replaceAll("&[a-z#0-9]+;", " ")
                .replaceAll(BOILERPLATE, " ").replaceAll(PROMOS, " ").replaceAll("\\s+", " ").trim();
    }

    static Instant parseDate(String s) {
        try {
            return ZonedDateTime.parse(s.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (Exception e) {
            return NOW;
        }
    }

    static List<Article> dedupe(List<Article> in) {
        Set<String> seen = new HashSet<>();
        List<Article> out = new ArrayList<>();
        for (Article a : in) if (seen.add(a.title().toLowerCase())) out.add(a);
        return out;
    }

    // ------------------------------------------------------------------ text analysis

    static String stem(String w) {
        return (w.length() > 4 && w.endsWith("s") && !w.endsWith("ss")) ? w.substring(0, w.length() - 1) : w;
    }

    /**
     * The edition of the story-detection rules, recorded with each prediction as d=. A prediction is graded
     * with the rules it was made under, so changing how stories are found never rescores claims already made.
     * Bump this whenever tokenize, the stopwords, PROMOS or GENERIC change.
     */
    static final String STORY_RULES = "3";

    /**
     * Reader call-outs ("Share your most outrageous experience when trying to rent a room in the UK") ask for
     * stories rather than report them; their wording ("find flatmates") became a "story" in November 2026.
     * From story rules 3 (2.4) articles whose headline starts like this are left out of story detection.
     */
    static final String CALLOUT = "(?i)^\\s*(share your|tell us|we[\u2019']d like to hear|have your say)\\b.*";

    /** Words a headline uses without naming a story, kept out of story detection from 2.2 on (not for tone). */
    static final Set<String> STOP2 = setOf("up here don doesn didn isn wasn aren weren haven hasn hadn won wouldn "
            + "couldn shouldn ll ve re via them us many including ago since around ahead come comes came know known long old "
            + "found yesterday tonight monday tuesday wednesday thursday friday saturday sunday weekend month months "
            + "january february march april june july august september october november december");

    /**
     * Words that can be part of a story's label but cannot be the story itself: they turn up in many unrelated
     * stories. In the first weeks of live runs, "government" stood for six different stories ("form
     * government", "government spokesperson" ...), so "will it still be in the top 5?" graded a word, not
     * a story. Tone words (NEG, POS) cannot lead a story either: they describe one rather than name it.
     */
    static final Set<String> GENERIC = stemSet("""
            government state states time times world country countries global four national local public official
            officials leader leaders president minister ministers party parties court review company companies
            firm firms business group groups home life work help face cost costs price prices street plan plans
            call calls move use need want look tell show high big top best next former across part end five six
            seven eight nine ten hundred thousand million billion resident residents police case cases issue
            issues change changes city cities man men woman women expert experts living biggest right left
            family families find finds""");

    /** May this word lead a story? */
    static boolean canLead(String term) { return canLead(term, 3); }

    static boolean canLead(String term, int rules) {
        if (rules < 3 && (term.equals("find"))) return true;   // made generic in story rules 3
        return !GENERIC.contains(term) && !NEG.contains(term) && !POS.contains(term);
    }

    /** Words for story detection, by the current rules. */
    static List<String> tokenize(String text) { return tokenize(text, false); }

    /**
     * Lower-case, split into words, drop stopwords and stem plurals. From 2.2: promotions are removed first,
     * "n't" is read as "not" (so "won't" no longer counts as the positive word "won"), and a word containing
     * a digit is dropped whole, so "$6.3bn" no longer yields a story called "bn". legacy gives the 2.1 rules,
     * for grading predictions made under them.
     */
    static List<String> tokenize(String text, boolean legacy) {
        List<String> out = new ArrayList<>();
        String t = text.toLowerCase();
        if (!legacy)
            t = t.replaceAll(PROMOS, " ").replaceAll("\\bwon[\u2019']t\\b", "will not")
                    .replaceAll("\\bcan[\u2019']t\\b", "can not").replaceAll("n[\u2019']t\\b", " not");
        for (String raw : t.split(legacy ? "[^a-z]+" : "[^a-z0-9]+")) {
            if (raw.length() < 2 || STOP.contains(raw)) continue;
            if (!legacy && (STOP2.contains(raw) || raw.chars().anyMatch(Character::isDigit))) continue;
            String s = stem(raw);
            FORMS.computeIfAbsent(s, k -> new HashMap<>()).merge(raw, 1, Integer::sum);
            out.add(s);
        }
        return out;
    }

    static String surface(String stem) {
        Map<String, Integer> m = FORMS.get(stem);
        if (m == null) return stem;
        return Collections.max(m.entrySet(), Map.Entry.comparingByValue()).getKey();
    }

    static Doc analyse(Article a) { return analyse(a, false); }

    static Doc analyse(Article a, boolean legacy) {
        List<String> tokens = tokenize(a.title() + " " + a.body(), legacy);
        Set<String> titleTerms = new HashSet<>(tokenize(a.title(), legacy));
        return new Doc(a, tokens, new HashSet<>(tokens), titleTerms);
    }

    static int netSentiment(Doc d) {
        int n = 0;
        for (String t : d.tokens()) {
            if (POS.contains(t)) n++;
            if (NEG.contains(t)) n--;
        }
        return n;
    }

    static double overlap(List<Doc> a, List<Doc> b) {
        Set<Doc> bs = Collections.newSetFromMap(new IdentityHashMap<>());
        bs.addAll(b);
        long common = a.stream().filter(bs::contains).count();
        return (double) common / Math.min(a.size(), b.size());
    }

    static Domain classify(List<Doc> story) {
        Domain best = Domain.GENERAL;
        int bestHits = 1; // need at least 2 hits to leave GENERAL
        for (var e : LEX.entrySet()) {
            int hits = 0;
            for (Doc d : story) for (String t : d.tokens()) if (e.getValue().contains(t)) hits++;
            if (hits > bestHits) { bestHits = hits; best = e.getKey(); }
        }
        return best;
    }

    static final int MOMENTUM_DAYS = 3;   // momentum compares today with the runs of this many previous days

    /** How a story's coverage is moving. label: accelerating, steady, fading, new or unclear. */
    record Momentum(String label, double before) {}

    /**
     * Momentum from the daily record: today's share of headlines against the story's average share on the runs
     * of the previous MOMENTUM_DAYS days (a run where it was outside the top 10 counts as 0). It must change
     * by at least 3 points and 30% to count as accelerating or fading.
     *
     * (Momentum used to compare article timestamps within a single fetch. Feeds mostly carry recent items, so
     * that almost always read as "accelerating".)
     */
    static Momentum momentumOf(List<HistRow> history, String term, double shareNow) {
        LocalDate from = TODAY.minusDays(MOMENTUM_DAYS);
        List<LocalDate> runs = history.stream().map(HistRow::date)
                .filter(d -> d.isBefore(TODAY) && !d.isBefore(from)).distinct().toList();
        if (runs.isEmpty()) return new Momentum("unclear", Double.NaN);
        double before = 0;
        for (LocalDate d : runs)
            before += history.stream().filter(r -> r.date().equals(d) && r.term().equals(term)).findFirst()
                    .map(HistRow::share).orElse(0.0);
        before /= runs.size();
        if (before == 0) return new Momentum("new", 0);
        double change = shareNow - before;
        if (change >= 0.03 && shareNow > before * 1.3) return new Momentum("accelerating", before);
        if (change <= -0.03 && shareNow < before * 0.7) return new Momentum("fading", before);
        return new Momentum("steady", before);
    }

    /** Momentum with the numbers behind it, for the report. */
    static String momentumDetail(Story s) {
        return switch (s.momentum()) {
            case "unclear" -> "unclear (no runs in the previous " + MOMENTUM_DAYS + " days to compare with)";
            case "new" -> "new (not in the top 10 on the previous " + MOMENTUM_DAYS + " days' runs)";
            default -> String.format(Locale.ROOT, "%s (%.0f%% of headlines today against %.0f%% on average over "
                    + "the previous %d days)", s.momentum(), s.share() * 100, s.shareBefore() * 100, MOMENTUM_DAYS);
        };
    }

    static String bestPhrase(String term, List<Doc> docs) {
        Map<String, Integer> counts = new HashMap<>();
        for (Doc d : docs) {
            List<String> t = d.tokens();
            for (int i = 0; i + 1 < t.size(); i++) {
                if (t.get(i).equals(term) || t.get(i + 1).equals(term))
                    counts.merge(t.get(i) + " " + t.get(i + 1), 1, Integer::sum);
            }
        }
        var best = counts.entrySet().stream().max(Map.Entry.comparingByValue());
        if (best.isPresent() && best.get().getValue() >= 2) {
            String[] p = best.get().getKey().split(" ");
            return surface(p[0]) + " " + surface(p[1]);
        }
        return surface(term);
    }

    static List<String> relatedTerms(String topTerm, List<Doc> story, int n) {
        Map<String, Integer> counts = new HashMap<>();
        for (Doc d : story) for (String t : d.terms()) if (!t.equals(topTerm)) counts.merge(t, 1, Integer::sum);
        return counts.entrySet().stream()
                .filter(e -> e.getValue() >= 2 && e.getKey().length() > 3)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(n).map(e -> surface(e.getKey())).toList();
    }

    /**
     * Today's stories from the headlines: every term in at least three articles, scored as
     * articles + 1.5 x (outlets - 1) + headline hits, ranked, and merged where their articles overlap.
     * legacy gives the 2.1 rules (no promotion stripping, digits and generic words allowed), used only to
     * grade predictions that were made under them.
     */
    static Snapshot snapshotOf(List<Article> articles, boolean legacy) { return snapshotOf(articles, legacy ? 1 : 3); }

    /**
     * Today's stories under a given edition of the story rules: 1 = the 2.1 rules, 2 = 2.2 and 2.3 (promotions
     * stripped, digits and generic words excluded), 3 = 2.4 on (also reader call-outs left out, and "find"
     * generic). Older predictions are graded under the edition they were made with.
     */
    static Snapshot snapshotOf(List<Article> articles, int rules) {
        boolean legacy = rules == 1;
        List<Doc> docs = articles.stream().filter(a -> rules < 3 || !a.title().matches(CALLOUT))
                .map(a -> analyse(a, legacy)).toList();
        Map<String, List<Doc>> index = new HashMap<>();
        for (Doc d : docs) for (String t : d.terms()) index.computeIfAbsent(t, k -> new ArrayList<>()).add(d);
        Map<String, Double> scores = new HashMap<>();
        for (var e : index.entrySet()) {
            List<Doc> ds = e.getValue();
            if (ds.size() < 3 || (!legacy && !canLead(e.getKey(), rules))) continue;
            long sources = ds.stream().map(d -> d.article().source()).distinct().count();
            long titleHits = ds.stream().filter(d -> d.titleTerms().contains(e.getKey())).count();
            scores.put(e.getKey(), ds.size() + 1.5 * (sources - 1) + titleHits);
        }
        List<String> ranked = scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey).toList();
        return new Snapshot(index, storyReps(ranked, index, 10), docs.size());
    }

    /** Collapse near-duplicate terms ("port", "strike") into one story each, best first. */
    static List<String> storyReps(List<String> ranked, Map<String, List<Doc>> index, int max) {
        List<String> reps = new ArrayList<>();
        for (String t : ranked) {
            boolean dup = false;
            for (String r : reps) if (overlap(index.get(t), index.get(r)) > 0.6) { dup = true; break; }
            if (!dup) reps.add(t);
            if (reps.size() >= max) break;
        }
        return reps;
    }

    // ------------------------------------------------------------------ the forecaster

    /** Another storyline worth watching: its readable label and how many articles mention it. */
    record Other(String label, int articles) {}

    /** The scenario narrative: one text per horizon (days, weeks, months), the alternative branch, a confidence label. */
    record Scenario(List<String> steps, String alternative, String confidence) {}

    /** Everything one forecasting run found and did. The terminal printer and the GUI only read this. */
    record RunResult(LocalDate date, int headlines, List<Story> top, Domain domain, long sources,
                     List<String> related, boolean anyPriorRuns, List<Pred> fresh, int added, boolean logged,
                     List<Pred> gradedNow, Map<String, Stat> record, List<Pred> preds,
                     List<Article> samples, List<Other> others, Scenario scenario) {
        Story lead() { return top.get(0); }
    }

    static void report(List<Article> articles, Path dir, boolean log) throws IOException {
        RunResult r;
        try {
            r = forecastRun(articles, dir, log);
        } catch (BusyException e) {
            System.out.println(e.getMessage());
            return;
        }
        if (r == null) {
            System.out.println("No topic appears in enough articles to call it a trend.");
            return;
        }
        printRun(r);
    }

    /**
     * One forecasting run: rank today's stories, grade predictions that have fallen due, measure the
     * leading stories, issue new predictions and (unless log is false) save everything.
     * Returns null when no story has enough coverage to call it a trend.
     */
    static RunResult forecastRun(List<Article> articles, Path dir, boolean log) throws IOException {
        return forecastRun(articles, dir, log, log);
    }

    /** As above; archive says whether a saving run also archives its headlines (replays don't). */
    static RunResult forecastRun(List<Article> articles, Path dir, boolean log, boolean archive) throws IOException {
        // saving runs hold the folder's lock from reading to writing, so two runs can't overwrite each other
        return log ? withLock(dir, () -> forecastRunUnlocked(articles, dir, true, archive))
                : forecastRunUnlocked(articles, dir, false, false);
    }

    static RunResult forecastRunUnlocked(List<Article> articles, Path dir, boolean log, boolean archive)
            throws IOException {
        // 1. Index and rank terms
        Snapshot snap = snapshotOf(articles, 3);
        if (snap.reps.isEmpty()) return null;
        Map<String, List<Doc>> index = snap.index;
        List<String> reps = snap.reps;
        Map<Integer, Snapshot> older = new HashMap<>();   // earlier story rules, built only if needed for grading

        // 2. Saved state: history and predictions
        List<HistRow> history = log ? loadHistory(dir) : new ArrayList<>();
        List<Pred> preds = log ? loadPreds(dir) : new ArrayList<>();
        boolean anyPriorRuns = history.stream().anyMatch(r -> r.date().isBefore(TODAY));

        // 3. Grade anything that has fallen due
        List<Pred> gradedNow = new ArrayList<>();
        for (int i = 0; i < preds.size(); i++) {
            Pred p = preds.get(i);
            if (!p.outcome().equals("PENDING")) continue;
            Snapshot s = snap;
            if (!STORY_RULES.equals(p.feature("d")) && !TODAY.isBefore(p.due())) {
                int rules = p.feature("d") == null ? 1 : Integer.parseInt(p.feature("d"));
                s = older.computeIfAbsent(rules, k -> snapshotOf(articles, k));   // graded by the rules it was made under
            }
            Pred r = resolve(p, s);
            if (r != p) {
                preds.set(i, r);
                if (r.graded()) gradedNow.add(r);
            }
        }
        Map<String, Stat> record = trackRecord(preds);

        // 4. Measure the leading stories, including a trend fit for each; the scenario is always about the
        // day's leading story, even when it is a topic that gets no predictions
        List<Story> top = chooseStories(reps, snap, history);

        Story lead = top.get(0).rank() == 1 ? top.get(0) : describe(1, reps.get(0), snap, history);
        List<Doc> story = lead.docs();
        String label = lead.label();
        List<String> related = relatedTerms(lead.term(), story, 8).stream()
                .filter(w -> !label.contains(w)).limit(3).toList();
        long sources = story.stream().map(d -> d.article().source()).distinct().count();
        Domain domain = classify(story);

        // 5. Issue new predictions for each leading story
        List<Pred> fresh = new ArrayList<>();
        for (Story s : top) fresh.addAll(makePredictions(s, history, preds));
        Set<String> known = preds.stream().map(Pred::id).collect(Collectors.toSet());
        List<Pred> toAdd = fresh.stream().filter(p -> !known.contains(p.id())).toList();
        if (log) {
            preds.addAll(toAdd);
            saveState(dir, history, preds, reps, snap, lead.term());
        }

        // 6. What else the reader needs
        List<Article> samples = story.stream()
                .sorted(Comparator.comparing((Doc d) -> d.article().published()).reversed())
                .limit(4).map(Doc::article).toList();
        List<Other> others = new ArrayList<>();
        for (int i = 1; i < Math.min(4, reps.size()); i++)
            others.add(new Other(bestPhrase(reps.get(i), index.get(reps.get(i))), index.get(reps.get(i)).size()));

        RunResult result = new RunResult(TODAY, snap.total, top, domain, sources, related, anyPriorRuns, fresh,
                toAdd.size(), log, gradedNow, record, preds, samples, others, scenario(lead, domain, related, sources));
        if (log) saveLatest(dir, result);
        if (archive) saveArchive(dir, articles);
        return result;
    }

    /** The template narrative for the dominant story. */
    static Scenario scenario(Story lead, Domain domain, List<String> related, long sources) {
        String label = lead.label();
        Tone tone = lead.tone();
        String ctx = related.isEmpty() ? "" : " (touching " + joinNatural(related) + ")";
        String[][] chain = chain(domain);
        int primary = tone == Tone.NEGATIVE ? 0 : tone == Tone.POSITIVE ? 1 : (lead.net() <= 0 ? 0 : 1);
        int alt = 1 - primary;

        List<String> steps = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String text = fill(chain[i][primary], label, ctx);
            if (i == 0) text += " " + momentumSentence(lead.momentum());
            steps.add(text);
        }
        String alternative = fill(chain[1][alt], label, ctx) + " " + fill(chain[2][alt], label, ctx);

        double conf = Math.min(1, lead.docs().size() / 15.0) * 0.5 + Math.min(1, sources / 4.0) * 0.3
                + (tone == Tone.MIXED ? 0.05 : 0.2);
        String confidence = conf < 0.4 ? "LOW" : conf < 0.7 ? "MODERATE" : "FAIRLY HIGH (for a heuristic)";
        return new Scenario(steps, alternative, confidence);
    }

    /** Print a run to the terminal. Reads the result only; computes nothing. */
    static void printRun(RunResult r) {
        Story lead = r.lead();
        Forecast fc = lead.fc();
        String bar = "=".repeat(WRAP);
        System.out.println(bar);
        System.out.println(" CASSANDRA - forecast for " + r.date() + ", from " + r.headlines() + " headlines");
        System.out.println(bar);

        System.out.println("\nDOMINANT STORY: \"" + lead.label() + "\"");
        System.out.println(wrap(String.format(Locale.ROOT,
                "Mentioned in %d of %d articles (%.0f%% of coverage) across %d outlet(s). Domain: %s. "
                        + "Tone: %s (net sentiment %+.2f per article). Momentum: %s.%s",
                lead.docs().size(), r.headlines(), lead.share() * 100, r.sources(), r.domain().name().toLowerCase(),
                lead.tone().name().toLowerCase(), lead.net(), momentumDetail(lead),
                r.related().isEmpty() ? "" : " Frequently linked with: " + String.join(", ", r.related()) + "."), ""));

        System.out.println("\nSAMPLE HEADLINES");
        for (Article a : r.samples()) System.out.println(wrap("- " + a.title() + " [" + a.source() + "]", "  "));

        // coverage forecast
        System.out.println("\nCOVERAGE FORECAST (share of headlines mentioning this story)");
        if (fc == null) {
            String why;
            if (!r.anyPriorRuns())
                why = "Not enough history yet to fit a trend (need observations on 3+ different days). "
                        + "Run Cassandra daily and this section will fill in.";
            else if (lead.firstSeen() == null)
                why = "New story: it was not in the top 10 on any earlier run, so there is no trend to fit yet. "
                        + "A trend needs 3+ days of data from the day a story first appears; until then the "
                        + "SHARE_UP forecast falls back on today's momentum.";
            else
                why = String.format(Locale.ROOT, "Young story: first in the top 10 on %s, which gives %d day(s) "
                        + "of data including today. A trend needs 3.", lead.firstSeen(), lead.points());
            System.out.println(wrap(why, "  "));
        } else {
            System.out.println(wrap(String.format(Locale.ROOT,
                    "Trend over %d days of data (since %s): %+.1f percentage points per day. Today %.0f%%.",
                    fc.n(), lead.firstSeen(), fc.slope() * 100, lead.share() * 100), "  "));
            for (int h : new int[]{3, 7}) {
                double mid = clamp(fc.at(h), 0, 1), w = 1.2816 * fc.predSd(h);
                System.out.println(String.format(Locale.ROOT, "  In %d days: about %.0f%% (80%% range %.0f%%-%.0f%%)",
                        h, mid * 100, clamp(mid - w, 0, 1) * 100, clamp(mid + w, 0, 1) * 100));
            }
        }

        // predictions
        List<Story> top = r.top();
        boolean skipped = top.get(top.size() - 1).rank() > top.size();
        System.out.println("\nPREDICTIONS FOR " + (skipped ? "" : "THE TOP ") + top.size()
                + (top.size() == 1 ? " STORY" : " STORIES") + " (logged and graded when due"
                + (skipped ? "; at most " + TOPIC_SLOTS + " perennial topic" + (TOPIC_SLOTS == 1 ? "" : "s") : "") + ")");
        for (Story s : top) {
            System.out.println(String.format(Locale.ROOT, "  %d. \"%s\" - %.0f%% of coverage%s%s", s.rank(), s.label(),
                    s.share() * 100, r.anyPriorRuns() && s.firstSeen() == null ? ", new today" : "",
                    s.topic() ? " (a perennial topic)" : ""));
            for (Pred p : r.fresh())
                if (p.term().equals(s.term()))
                    System.out.println(wrap("- " + statement(p) + "  -> " + pct(p.p())
                            + startingPoint(p), "     ", "       "));
        }
        if (!r.logged()) System.out.println("  (--no-log: these were not saved and cannot be graded later)");
        else if (r.added() == 0) System.out.println("  (already logged earlier today)");

        // scenario
        System.out.println("\nMOST LIKELY SEQUENCE OF EVENTS");
        String[] horizons = {"Next few days", "Coming weeks", "Coming months"};
        for (int i = 0; i < 3; i++) {
            System.out.println(wrap(horizons[i] + ": " + r.scenario().steps().get(i), "  "));
            System.out.println();
        }
        System.out.println("ALTERNATIVE BRANCH");
        System.out.println(wrap("If the early signs above do not hold: " + r.scenario().alternative(), "  "));
        System.out.println("\nSCENARIO CONFIDENCE: " + r.scenario().confidence());

        // graded this run + track record
        if (!r.gradedNow().isEmpty()) {
            System.out.println("\nGRADED TODAY");
            for (Pred p : r.gradedNow())
                System.out.println(wrap("- [" + (p.outcome().equals("TRUE") ? "CAME TRUE" : "DID NOT HAPPEN") + "] "
                        + statement(p) + " (forecast " + pct(p.p()) + ")", "  "));
        }
        printTrackRecord(r.record(), r.preds(), r.logged());

        System.out.println("\nOTHER STORYLINES TO WATCH");
        for (Other o : r.others()) System.out.println(wrap("- " + o.label() + " (" + o.articles() + " articles)", "  "));

        System.out.println("\nNOTE: Cassandra cannot see the future. Her probabilities start as educated guesses and are "
                + "only as good as her track record shows. Do not use her output for financial, political or "
                + "safety decisions.");
    }

    // ------------------------------------------------------------------ predictions

    /** Measure one of today's leading stories: label, tone, momentum, share and trend. */
    static Story describe(int rank, String term, Snapshot snap, List<HistRow> history) {
        List<Doc> ds = snap.index.get(term);
        double net = ds.stream().mapToInt(Cassandra::netSentiment).average().orElse(0);
        Tone tone = net <= -0.5 ? Tone.NEGATIVE : net >= 0.5 ? Tone.POSITIVE : Tone.MIXED;
        double share = snap.share(term);
        List<double[]> pts = trendPoints(history, term, share);
        Momentum m = momentumOf(history, term, share);
        return new Story(rank, term, ds, bestPhrase(term, ds), net, tone, m.label(), share,
                firstSeen(history, term), pts.size(), fit(pts), m.before(), isTopic(history, term));
    }

    static int TOPIC_SLOTS = 1;              // how many perennial topics may take prediction slots each run
    static final int TOPIC_WINDOW = 14;      // days looked back to decide whether a story is a perennial topic
    static final int TOPIC_MIN_RUNS = 7;     // runs needed in that window before anything counts as a topic
    static final double TOPIC_SHARE = 0.7;   // share of those runs it must have been in the top 10

    /**
     * Is this a perennial topic rather than a news story? A topic is a subject that is in the news almost every
     * day ("ai", "tech", "trump"): in the top 10 on at least 70% of the runs in the last 14 days, with at least
     * 7 runs to judge by. Added in 2.4: in the first month of live runs, four such topics took 118 of 163
     * "still in the top 5" predictions. They stayed 90% of the time, while news stories stayed 40% of the
     * time, and averaging the two made her too cautious about topics and too confident about stories.
     */
    static boolean isTopic(List<HistRow> history, String term) {
        LocalDate from = TODAY.minusDays(TOPIC_WINDOW);
        Set<LocalDate> runs = new HashSet<>(), in = new HashSet<>();
        for (HistRow h : history) {
            if (h.date().isBefore(from) || !h.date().isBefore(TODAY)) continue;
            runs.add(h.date());
            if (h.term().equals(term)) in.add(h.date());
        }
        return runs.size() >= TOPIC_MIN_RUNS && in.size() >= TOPIC_SHARE * runs.size();
    }

    /**
     * The stories that get predictions: the leading stories in rank order, except that at most TOPIC_SLOTS of
     * them may be perennial topics, so the rest of the slots go to news stories further down the top 10. If
     * nothing qualifies (every leading story is a topic and no slots are allowed), the leading story is used.
     */
    static List<Story> chooseStories(List<String> reps, Snapshot snap, List<HistRow> history) {
        List<Story> out = new ArrayList<>();
        int topics = 0;
        for (int i = 0; i < reps.size() && out.size() < PREDICTED_STORIES; i++) {
            Story s = describe(i + 1, reps.get(i), snap, history);
            if (s.topic() && topics >= TOPIC_SLOTS) continue;
            if (s.topic()) topics++;
            out.add(s);
        }
        if (out.isEmpty()) out.add(describe(1, reps.get(0), snap, history));
        return out;
    }

    static final int BASE_PRIOR_WEIGHT = 10;   // pseudo-results pulling a group's rate towards its parent's

    /**
     * Start from the base rate of this prediction type (how often its claims have come true so far), then
     * refine it through each piece of evidence in turn: the rate among past predictions that shared that
     * evidence, shrunk towards the previous step as (hits + k * parent) / (n + k), k = BASE_PRIOR_WEIGHT.
     * A group with few results therefore stays close to the base rate, and evidence only moves the
     * probability as far as the record shows it matters. Only results already known today are used.
     *
     * guess is her (bias-corrected) first guess for this prediction. It counts as MIN_FOR_CALIBRATION
     * results of its own, so the starting point moves smoothly from her guess to the record as results arrive:
     * start = (hits + w * guess) / (n + w). With w = 5, five results count as much as her guess and thirty
     * outweigh it six to one. (Until version 2.1 she switched abruptly from her guess to the base rate at
     * the fifth result, trusting a rate measured on five results completely.)
     *
     * The evidence then has to earn its say (from 2.3): the probability issued is
     * start + w x (evidence-based - start), where w is the weight the evidence has earned (evidenceWeight).
     *
     * Returns {probability, base rate, results, start, evidence-based, weight}, or null while the type has
     * no graded result yet.
     */
    static double[] fromBaseRate(List<Pred> known, String key, double guess, String... evidence) {
        List<Pred> group = known.stream()
                .filter(p -> p.graded() && p.key().equals(key) && !resolvedOn(p).isAfter(TODAY)).toList();
        if (group.isEmpty()) return null;
        int n0 = group.size();
        long hits0 = group.stream().filter(p -> p.outcome().equals("TRUE")).count();
        double base = (hits0 + 0.5) / (n0 + 1.0);
        double w = MIN_FOR_CALIBRATION;
        double p = (hits0 + w * guess) / (n0 + w);
        double start = clamp(p, 0.03, 0.97);
        for (String e : evidence) {
            String[] kv = e.split("=", 2);
            group = group.stream().filter(x -> kv[1].equals(x.feature(kv[0]))).toList();
            long hits = group.stream().filter(x -> x.outcome().equals("TRUE")).count();
            p = (hits + BASE_PRIOR_WEIGHT * p) / (group.size() + BASE_PRIOR_WEIGHT);
        }
        double ev = clamp(p, 0.03, 0.97), wt = evidenceWeight(known, key);
        return new double[]{clamp(start + wt * (ev - start), 0.03, 0.97), base, n0, start, ev, wt};
    }

    static final int EVIDENCE_PRIOR = 20;   // results before the evidence's own record counts half

    /**
     * The edition of the evidence each prediction weighs, recorded as x=. The say the evidence has earned
     * belongs to the evidence that earned it, so evidenceWeight() only learns from predictions made with the
     * current evidence. Edition 2 (2.4) added whether the story is a perennial topic (p=). Bump this whenever
     * the evidence passed to pred() changes.
     */
    static final String EVIDENCE_RULES = "2";

    /**
     * How much say the evidence (rank, momentum, trend ...) has earned for this prediction type, from 0 to 1.
     * Each prediction made since 2.3 records two probabilities: where she started (q=, the base rate blended
     * with her first guess) and where the evidence took her (e=). Over the type's graded results known today,
     * the weight w that would have scored best is found by least squares, w* = sum (e - q)(y - q) / sum (e - q)^2,
     * kept between 0 and 1, then shrunk by n / (n + EVIDENCE_PRIOR). So the evidence has no say until it has
     * shown on her own record that it helps; when it has pointed the wrong way, w* is 0 and she sticks with
     * the start. Both probabilities were made before the outcome was known, so this is an honest test.
     */
    static double evidenceWeight(List<Pred> known, String key) {
        double num = 0, den = 0;
        int n = 0;
        for (Pred p : known) {
            if (!p.graded() || !p.key().equals(key) || resolvedOn(p).isAfter(TODAY)) continue;
            if (!EVIDENCE_RULES.equals(p.feature("x"))) continue;   // the say was earned by other evidence
            String q = p.feature("q"), e = p.feature("e");
            if (q == null || e == null) continue;
            double dq = Double.parseDouble(q), d = Double.parseDouble(e) - dq, y = p.outcome().equals("TRUE") ? 1 : 0;
            num += d * (y - dq);
            den += d * d;
            n++;
        }
        if (n == 0 || den < 1e-9) return 0;
        return clamp(num / den, 0, 1) * n / (n + (double) EVIDENCE_PRIOR);
    }

    /** How long a story has already held on: consecutive earlier days in the top 5, as an evidence bucket. */
    static String streakBucket(int streak) {
        return streak == 0 ? "0" : streak <= 2 ? "1-2" : "3+";
    }

    static String trendBucket(Forecast fc) {
        if (fc == null) return "none";
        double z = fc.slope() * 3 / fc.predSd(3);
        return z > 0.5 ? "up" : z < -0.5 ? "down" : "flat";
    }

    static List<Pred> makePredictions(Story s, List<HistRow> history, List<Pred> known) {
        List<Pred> out = new ArrayList<>();
        String term = s.term(), label = s.label(), momentum = s.momentum();
        Tone tone = s.tone();
        double net = s.net(), shareNow = s.share();
        Forecast fc = s.fc();

        // persistence: how many consecutive earlier days was this story already in the top 5?
        int streak = 0;
        List<LocalDate> dates = history.stream().map(HistRow::date).filter(d -> d.isBefore(TODAY))
                .distinct().sorted(Comparator.reverseOrder()).toList();
        for (LocalDate d : dates) {
            boolean in = history.stream().anyMatch(r -> r.date().equals(d) && r.term().equals(term) && r.rank() <= 5);
            if (in) streak++; else break;
        }
        double mom = momentum.equals("accelerating") ? 0.10 : momentum.equals("fading") ? -0.15 : 0;
        // lower-ranked stories are less secure in the top 5, so their prior starts lower
        double top3 = clamp(0.62 - RANK_PENALTY * (s.rank() - 1) + 0.05 * Math.min(streak, 5) + mom, 0.10, 0.92);
        // a story that leads the news rarely vanishes within a week: 7 days is only a little less likely than 3
        // (before 2.1 this was 15 points lower, and TOP5@7 claims came true far more often than she said)
        double top7 = clamp(top3 - 0.05, 0.10, 0.92);

        // the hand-set priors above are her first guesses; once a type has a record, pred() starts from its base rate
        String r = "r=" + s.rank(), m = "m=" + momentum, k = "k=" + streakBucket(streak);
        String tp = "p=" + (s.topic() ? "topic" : "story");   // first: the strongest clue on real headlines
        out.add(pred(term, label, "TOP5", 3, "-", top3, known, tp, r, m, k));
        out.add(pred(term, label, "TOP5", 7, "-", top7, known, tp, r, m, k));

        // Will its share of coverage be higher in 3 days than today? A story is chosen for being among
        // today's biggest, so its share today is usually near its peak and more often falls than rises
        // (regression to the mean). Her first guess therefore leans towards "no" even when the trend is up.
        double up;
        if (fc != null) up = 0.12 + 0.5 * phi(fc.slope() * 3 / fc.predSd(3));
        else up = momentum.equals("accelerating") ? 0.40 : momentum.equals("fading") ? 0.15
                : momentum.equals("new") ? 0.30 : 0.25;
        out.add(pred(term, label, "SHARE_UP", 3, String.format(Locale.ROOT, "%.4f", shareNow),
                clamp(up, 0.05, 0.95), known, tp, "t=" + trendBucket(fc), m, r));

        // Will it still be in the news with the same tone? Tone belongs to the story more than to the day, so
        // it usually holds, but the story must also still be there: a story that fades counts as a miss.
        // (TONE_PERSIST, used until 2.2, was voided when the story faded, hiding exactly the likeliest misses.)
        if (tone != Tone.MIXED) {
            double a = Math.abs(net);
            double pt = (a >= 1.5 ? 0.82 : a >= 1.0 ? 0.75 : 0.68) * clamp(0.92 - 0.04 * (s.rank() - 1), 0.5, 1);
            out.add(pred(term, label, "TONE_HOLDS", 3, tone == Tone.NEGATIVE ? "NEG" : "POS", pt, known,
                    tp, "s=" + (a >= 1.5 ? "strong" : a >= 1.0 ? "medium" : "mild"), r));
        }
        return out;
    }

    /**
     * One prediction. Her hand-set first guess is corrected for the bias her record shows for this type
     * (calibrate); then, once the type has any graded results, the probability starts from a blend of that
     * corrected guess and the type's base rate and is refined by the evidence (fromBaseRate).
     */
    static Pred pred(String term, String label, String kind, int days, String param, double firstGuess,
                     List<Pred> known, String... evidence) {
        LocalDate due = TODAY.plusDays(days);
        String key = kind + "@" + days;
        double guess = calibrate(firstGuess, guessRecord(known, key));
        double[] b = fromBaseRate(known, key, guess, evidence);
        String features = String.join(";", evidence) + ";g=" + GUESS_RULES + ";d=" + STORY_RULES + ";x=" + EVIDENCE_RULES;
        double p;
        if (b != null) {
            p = b[0];
            features += String.format(Locale.ROOT, ";b=%.4f;n=%d;q=%.4f;e=%.4f;w=%.2f", b[1], (int) b[2], b[3], b[4], b[5]);
        } else {
            p = guess;
        }
        String id = TODAY + "-" + kind + days + "-" + term;
        return new Pred(id, TODAY, due, term, label.replace('\t', ' '), kind, param, firstGuess, p, "PENDING", "-",
                features);
    }

    static String statement(Pred p) {
        return switch (p.kind()) {
            case "TOP5" -> "By " + p.due() + ", \"" + p.label() + "\" will " + (inTopFive(p) ? "still " : "")
                    + "be among the top 5 stories.";
            case "SHARE_UP" -> "By " + p.due() + ", \"" + p.label() + "\" will take a larger share of headlines than on "
                    + p.made() + " (" + String.format(Locale.ROOT, "%.0f%%", Double.parseDouble(p.param()) * 100) + ").";
            case "TONE_PERSIST" -> "On " + p.due() + ", coverage of \"" + p.label() + "\" will still be clearly "
                    + (p.param().equals("NEG") ? "negative" : "positive") + " in tone.";
            case "TONE_HOLDS" -> "On " + p.due() + ", \"" + p.label() + "\" will still be in the news, with coverage "
                    + "still clearly " + (p.param().equals("NEG") ? "negative" : "positive") + " in tone.";
            default -> p.kind() + " " + p.label();
        };
    }

    /** A prediction type ("TOP5@3") in words, without the code. */
    static String typeLabel(String key) {
        String[] k = key.split("@");
        String what = switch (k[0]) {
            case "TOP5" -> "Still in the top 5";
            case "SHARE_UP" -> "Larger share of headlines";
            case "TONE_PERSIST" -> "Tone stays the same";
            case "TONE_HOLDS" -> "Still in the news, same tone";
            default -> k[0];
        };
        return what + " after " + (k.length > 1 ? k[1] : "?") + " days";
    }

    static String outcomeText(Pred p) {
        return switch (p.outcome()) {
            case "TRUE" -> "Came true";
            case "FALSE" -> "Didn't happen";
            case "VOID" -> "Void";
            default -> "Pending";
        };
    }

    /** What a prediction claims, without its date. */
    static String claim(Pred p) {
        return switch (p.kind()) {
            case "TOP5" -> "Still in the top 5";
            case "SHARE_UP" -> "Bigger share than "
                    + String.format(Locale.ROOT, "%.0f%%", Double.parseDouble(p.param()) * 100);
            case "TONE_PERSIST" -> "Coverage still " + (p.param().equals("NEG") ? "negative" : "positive");
            case "TONE_HOLDS" -> "In the news, still " + (p.param().equals("NEG") ? "negative" : "positive");
            default -> p.kind();
        };
    }

    /** Write predictions as CSV (RFC 4180 quoting). Returns how many were written. */
    static int writePredictionsCsv(Path target, List<Pred> ps) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("id,made,due,story,term,type,claim,statement,probability,probability_before_recalibration,"
                + "outcome,graded_on");
        for (Pred p : ps)
            lines.add(String.join(",", csv(p.id()), p.made().toString(), p.due().toString(), csv(p.label()),
                    csv(p.term()), csv(p.key()), csv(claim(p)), csv(statement(p)),
                    String.format(Locale.ROOT, "%.4f", p.p()), String.format(Locale.ROOT, "%.4f", p.pRaw()),
                    csv(outcomeText(p)), p.resolved().equals("-") ? "" : p.resolved()));
        Files.write(target, lines, StandardCharsets.UTF_8);
        return ps.size();
    }

    static String csv(String s) {
        return s.contains(",") || s.contains("\"") || s.contains("\n") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    /** Grade a prediction if it is due. Returns the same object if it is not yet due. */
    static Pred resolve(Pred p, Snapshot s) {
        if (TODAY.isBefore(p.due())) return p;
        if (TODAY.isAfter(p.due().plusDays(GRACE_DAYS))) return p.with("VOID", TODAY.toString());
        switch (p.kind()) {
            case "TOP5":
                return p.with(String.valueOf(s.inTop5(p.term())).toUpperCase(), TODAY.toString());
            case "SHARE_UP":
                return p.with(String.valueOf(s.share(p.term()) > Double.parseDouble(p.param())).toUpperCase(),
                        TODAY.toString());
            case "TONE_PERSIST": {
                OptionalDouble n = s.net(p.term());
                if (n.isEmpty()) return p.with("VOID", TODAY.toString());
                boolean hit = p.param().equals("NEG") ? n.getAsDouble() <= -0.5 : n.getAsDouble() >= 0.5;
                return p.with(String.valueOf(hit).toUpperCase(), TODAY.toString());
            }
            case "TONE_HOLDS": {   // as above, but a story with too few headlines to measure has faded: a miss
                OptionalDouble n = s.net(p.term());
                boolean hit = n.isPresent()
                        && (p.param().equals("NEG") ? n.getAsDouble() <= -0.5 : n.getAsDouble() >= 0.5);
                return p.with(String.valueOf(hit).toUpperCase(), TODAY.toString());
            }
            default:
                return p.with("VOID", TODAY.toString());
        }
    }

    // ------------------------------------------------------------------ calibration and scoring

    static Map<String, Stat> trackRecord(List<Pred> preds) {
        Map<String, List<Pred>> by = new TreeMap<>();
        for (Pred p : preds) if (p.graded()) by.computeIfAbsent(p.key(), k -> new ArrayList<>()).add(p);
        Map<String, Stat> out = new TreeMap<>();
        for (var e : by.entrySet()) out.put(e.getKey(), stat(e.getValue()));
        return out;
    }

    static Stat stat(List<Pred> ps) {
        int hits = 0;
        double raw = 0, brier = 0;
        for (Pred p : ps) {
            double y = p.outcome().equals("TRUE") ? 1 : 0;
            hits += (int) y;
            raw += p.pRaw();
            brier += (p.p() - y) * (p.p() - y);
        }
        return new Stat(ps.size(), hits, raw / ps.size(), brier / ps.size());
    }

    /**
     * The edition of her hand-set first-guess rules, recorded with each prediction as g=. Version 2.1 rewrote
     * the rules, so the bias measured on older guesses says nothing about the new ones; calibrate() only
     * learns from guesses made under the current rules. Bump this whenever makePredictions' priors change.
     */
    static final String GUESS_RULES = "2";

    /** The graded record, known today, of this type's first guesses made under the current rules (or null). */
    static Stat guessRecord(List<Pred> known, String key) {
        List<Pred> ps = known.stream().filter(p -> p.graded() && p.key().equals(key)
                && !resolvedOn(p).isAfter(TODAY) && GUESS_RULES.equals(p.feature("g"))).toList();
        return ps.isEmpty() ? null : stat(ps);
    }

    /**
     * Shift a first guess in logit space by the bias her guesses of this type have shown: if they have averaged
     * 50% on claims that came true 25% of the time, later guesses move down. The shift is damped by
     * n / (n + 10), so a short record moves them only a little.
     */
    static double calibrate(double p, Stat s) {
        if (s == null || s.n() == 0) return p;
        double rate = clamp((s.hits() + 0.5) / (s.n() + 1.0), 0.02, 0.98);
        double mean = clamp(s.meanRaw(), 0.02, 0.98);
        double w = s.n() / (s.n() + 10.0);
        return clamp(sigmoid(logit(p) + w * (logit(rate) - logit(mean))), 0.03, 0.97);
    }

    static void printTrackRecord(Map<String, Stat> record, List<Pred> preds, boolean log) {
        System.out.println("\nCASSANDRA'S TRACK RECORD");
        long pending = preds.stream().filter(p -> p.outcome().equals("PENDING")).count();
        if (!log) { System.out.println("  (--no-log: no saved state)"); return; }
        if (record.isEmpty()) {
            System.out.println(wrap("No predictions have been graded yet. Predictions fall due 3 and 7 days after they "
                    + "are made, so run Cassandra daily and a record will build up. Pending: " + pending + ".", "  "));
            return;
        }
        System.out.println("  type             graded  came true  avg forecast  Brier (lower is better)");
        int n = 0;
        double sumB = 0;
        for (var e : record.entrySet()) {
            Stat s = e.getValue();
            System.out.println(String.format(Locale.ROOT, "  %-16s %6d  %8.0f%%  %11.0f%%  %.3f",
                    e.getKey(), s.n(), 100.0 * s.hits() / s.n(), 100 * s.meanRaw(), s.brier()));
            n += s.n();
            sumB += s.brier() * s.n();
        }
        double overall = sumB / n;
        System.out.println(wrap(String.format(Locale.ROOT,
                "Overall Brier score %.3f over %d graded predictions (a coin-flip forecaster scores 0.250; "
                        + "a perfect one 0.000). %s Pending: %d.", overall, n,
                overall < 0.25 ? "Cassandra is currently beating a coin flip."
                        : "Cassandra is NOT currently beating a coin flip - treat her forecasts accordingly.",
                pending), "  "));
        List<Pred> graded = preds.stream().filter(Pred::graded).toList();
        Map<String, Double> base = baseRates(graded);
        List<Pred> comp = graded.stream().filter(p -> base.containsKey(p.id())).toList();
        double ref = brier(comp, p -> base.get(p.id()));
        if (comp.size() >= MIN_FOR_VERDICT && ref > 0)
            System.out.println(wrap(String.format(Locale.ROOT, "Skill against a base-rate forecaster: %+.2f over %d "
                    + "comparable predictions (above 0 means she adds something beyond \"what usually happens\"). "
                    + "Run with --report for the full picture.", 1 - brier(comp, Pred::p) / ref, comp.size()), "  "));
        else
            System.out.println(wrap("Too early to compare her with a base-rate forecaster (" + comp.size() + " of "
                    + MIN_FOR_VERDICT + " comparable predictions). Run with --report for details.", "  "));
        System.out.println(wrap("Each type's probabilities lean on its own record as results arrive: after "
                + MIN_FOR_CALIBRATION + " graded results the record counts as much as her first guess.", "  "));
    }

    // ------------------------------------------------------------------ accuracy report (--report)

    static final int BOOTSTRAP = 2000;     // resamples for the skill-score interval
    static final int BASE_WARMUP = 5;      // earlier results of a type the base-rate forecaster needs
    static final int MIN_FOR_VERDICT = 30; // comparable predictions needed before --report gives a verdict
    static final int MIN_STORIES = 10;     // stories needed before the by-story interval is reliable

    static double outcome(Pred p) { return p.outcome().equals("TRUE") ? 1 : 0; }

    static LocalDate resolvedOn(Pred p) {
        try { return LocalDate.parse(p.resolved()); } catch (RuntimeException e) { return p.due(); }
    }

    static double brier(List<Pred> ps, java.util.function.ToDoubleFunction<Pred> forecast) {
        if (ps.isEmpty()) return Double.NaN;
        double s = 0;
        for (Pred p : ps) { double d = forecast.applyAsDouble(p) - outcome(p); s += d * d; }
        return s / ps.size();
    }

    /**
     * The benchmark forecaster: for each prediction it forecasts how often claims of the same type
     * (kind and horizon) had come true among those already graded when the prediction was made.
     * It only uses information that existed at the time, so it is a fair, beatable opponent.
     * Predictions made before BASE_WARMUP results of their type were known are left out of the map:
     * a benchmark with no history would just say 50%, and beating that proves nothing.
     */
    static Map<String, Double> baseRates(List<Pred> graded) {
        Map<String, Double> out = new HashMap<>();
        for (Pred p : graded) {
            int n = 0, hits = 0;
            for (Pred q : graded)
                if (q.key().equals(p.key()) && q != p && !resolvedOn(q).isAfter(p.made())) {
                    n++;
                    hits += (int) outcome(q);
                }
            if (n >= BASE_WARMUP) out.put(p.id(), (hits + 0.5) / (n + 1.0));
        }
        return out;
    }

    /**
     * 90% bootstrap interval for the skill score 1 - B(Cassandra) / B(base rate), resampling whole groups of
     * predictions rather than single ones. Predictions that tend to succeed or fail together must be resampled
     * together, or the interval looks narrower than it really is. Two kinds of link matter:
     *  - by day: predictions made on the same day are about the same day's news;
     *  - by story: the same story is predicted about on several days running (term is its tracked key).
     * skillIntervals() computes both, and the verdict uses the wider range (the lower of the two lower ends and
     * the higher of the two upper ends), so neither kind of link can make her look better than she is.
     * (Until 2.5 only days were resampled.)
     */
    static double[] skillInterval(List<Pred> graded, Map<String, Double> base,
                                  java.util.function.Function<Pred, Object> group) {
        Map<String, double[]> byGroup = new TreeMap<>();
        for (Pred p : graded) {   // group -> {sum Brier Cassandra, sum Brier base}
            double[] s = byGroup.computeIfAbsent(String.valueOf(group.apply(p)), k -> new double[2]);
            s[0] += Math.pow(p.p() - outcome(p), 2);
            s[1] += Math.pow(base.get(p.id()) - outcome(p), 2);
        }
        List<double[]> days = new ArrayList<>(byGroup.values());
        int n = days.size();
        Random rnd = new Random(42);
        double[] skills = new double[BOOTSTRAP];
        for (int k = 0; k < BOOTSTRAP; k++) {
            double sb = 0, sr = 0;
            for (int i = 0; i < n; i++) { double[] d = days.get(rnd.nextInt(n)); sb += d[0]; sr += d[1]; }
            skills[k] = sr == 0 ? 0 : 1 - sb / sr;
        }
        Arrays.sort(skills);
        return new double[]{skills[(int) (0.05 * BOOTSTRAP)], skills[(int) (0.95 * BOOTSTRAP) - 1]};
    }

    /** The two intervals and the range used: {by day, by story, wider of the two}. */
    static double[][] skillIntervals(List<Pred> graded, Map<String, Double> base) {
        double[] day = skillInterval(graded, base, Pred::made);
        double[] story = skillInterval(graded, base, Pred::term);
        return new double[][]{day, story, {Math.min(day[0], story[0]), Math.max(day[1], story[1])}};
    }

    static String num(double v, String fmt) { return Double.isNaN(v) ? "n/a" : String.format(Locale.ROOT, fmt, v); }

    enum Verdict { TOO_EARLY, BEATING, WORSE, UNCLEAR }

    /** One prediction type's scores. skill is NaN when no prediction of this type can be compared yet. */
    record TypeRow(String key, int n, double hitRate, double avgForecast, double brier, double skill, int comparable) {}

    /** One reliability band: forecasts from lo to hi, how many, their average, and how often they came true. */
    record Bin(double lo, double hi, int n, double avgForecast, double observed) {
        String verdict() {
            double gap = (observed - avgForecast) * 100;
            return n < 5 ? "too few to judge"
                    : Math.abs(gap) <= 10 ? "well calibrated"
                    : gap < 0 ? String.format(Locale.ROOT, "forecasts too high by %.0f pts", -gap)
                    : String.format(Locale.ROOT, "forecasts too low by %.0f pts", gap);
        }
    }

    /**
     * One week of grades (by date graded). brier/brierRaw: all graded that week. The comp* fields cover only
     * the predictions the base-rate forecaster could also make, so both face the same questions; NaN if none.
     */
    record WeekRow(LocalDate week, int n, double brier, double brierRaw,
                   int comparable, double compBrier, double compRaw, double compBase) {}

    /**
     * Everything the accuracy report shows. bCass/bRaw/bCoin cover all graded predictions; cCass/cBase only
     * the comparable ones. ci is the 90% interval on the skill score, or null while it is too early to judge.
     */
    record Accuracy(Path dir, int logged, int pending, int voided, List<Pred> graded, List<Pred> comparable,
                    double bCass, double bRaw, double bCoin, double cCass, double cBase, double skill, double[] ci,
                    Verdict verdict, int recalibrated, List<TypeRow> types, List<Bin> bins, List<WeekRow> weeks,
                    double[] ciDay, double[] ciStory, int days, int stories) {}

    /** Load and score a data directory's predictions, or return null if it has none. */
    static Accuracy loadAccuracy(Path dir) {
        if (!Files.exists(dir.resolve("predictions.tsv"))) return null;
        return computeAccuracy(loadPreds(dir), dir);
    }

    static Accuracy computeAccuracy(List<Pred> preds, Path dir) {
        List<Pred> graded = preds.stream().filter(Pred::graded)
                .sorted(Comparator.comparing(Cassandra::resolvedOn).thenComparing(Pred::id)).toList();
        int pending = (int) preds.stream().filter(p -> p.outcome().equals("PENDING")).count();
        int voided = (int) preds.stream().filter(p -> p.outcome().equals("VOID")).count();

        Map<String, Double> base = baseRates(graded);
        java.util.function.ToDoubleFunction<Pred> baseOf = p -> base.get(p.id());
        List<Pred> comp = graded.stream().filter(p -> base.containsKey(p.id())).toList();
        double bCass = brier(graded, Pred::p), bRaw = brier(graded, Pred::pRaw), bCoin = brier(graded, p -> 0.5);
        double cCass = brier(comp, Pred::p), cBase = brier(comp, baseOf);
        double skill = comp.isEmpty() || cBase == 0 ? Double.NaN : 1 - cCass / cBase;

        double[] ci = null, ciDay = null, ciStory = null;
        int nDays = (int) comp.stream().map(Pred::made).distinct().count();
        int nStories = (int) comp.stream().map(Pred::term).distinct().count();
        Verdict verdict = Verdict.TOO_EARLY;
        if (comp.size() >= MIN_FOR_VERDICT) {
            double[][] cis = skillIntervals(comp, base);
            ciDay = cis[0];
            ciStory = cis[1];
            ci = cis[2];
            verdict = ci[0] > 0 ? Verdict.BEATING : ci[1] < 0 ? Verdict.WORSE : Verdict.UNCLEAR;
        }
        int recal = (int) graded.stream().filter(p -> Math.abs(p.p() - p.pRaw()) > 1e-9).count();

        List<TypeRow> types = new ArrayList<>();
        Map<String, List<Pred>> byType = new TreeMap<>();
        for (Pred p : graded) byType.computeIfAbsent(p.key(), k -> new ArrayList<>()).add(p);
        for (var e : byType.entrySet()) {
            List<Pred> ps = e.getValue();
            List<Pred> cs = ps.stream().filter(p -> base.containsKey(p.id())).toList();
            double cb = brier(cs, Pred::p), cr = brier(cs, baseOf);
            types.add(new TypeRow(e.getKey(), ps.size(), ps.stream().mapToDouble(Cassandra::outcome).average().orElse(0),
                    ps.stream().mapToDouble(Pred::p).average().orElse(0), brier(ps, Pred::p),
                    cs.isEmpty() || cr == 0 ? Double.NaN : 1 - cb / cr, cs.size()));
        }

        List<Bin> bins = new ArrayList<>();
        for (int k = 0; k < 5; k++) {
            int kk = k;
            List<Pred> bin = graded.stream().filter(p -> Math.min(4, (int) (p.p() * 5)) == kk).toList();
            bins.add(new Bin(k * 0.2, k * 0.2 + 0.2, bin.size(),
                    bin.stream().mapToDouble(Pred::p).average().orElse(0),
                    bin.stream().mapToDouble(Cassandra::outcome).average().orElse(0)));
        }

        List<WeekRow> weeks = new ArrayList<>();
        Map<LocalDate, List<Pred>> byWeek = new TreeMap<>();
        for (Pred p : graded) {
            LocalDate d = resolvedOn(p);
            byWeek.computeIfAbsent(d.minusDays(d.getDayOfWeek().getValue() - 1), k -> new ArrayList<>()).add(p);
        }
        for (var e : byWeek.entrySet()) {
            List<Pred> ps = e.getValue();
            List<Pred> cs = ps.stream().filter(p -> base.containsKey(p.id())).toList();
            weeks.add(new WeekRow(e.getKey(), ps.size(), brier(ps, Pred::p), brier(ps, Pred::pRaw),
                    cs.size(), brier(cs, Pred::p), brier(cs, Pred::pRaw), brier(cs, baseOf)));
        }
        return new Accuracy(dir, preds.size(), pending, voided, graded, comp, bCass, bRaw, bCoin, cCass, cBase,
                skill, ci, verdict, recal, types, bins, weeks, ciDay, ciStory, nDays, nStories);
    }

    static void accuracyReport(Path dir) {
        Accuracy a = loadAccuracy(dir);
        if (a == null) {
            System.out.println("No predictions found in " + dir.toAbsolutePath() + ". Run Cassandra a few times first "
                    + "(or pass --data=DIR / --demo to point at another data directory).");
            return;
        }
        printAccuracy(a);
    }

    /** How a prediction's probability was set, judged from the evidence recorded with it. */
    static String method(Pred p) {
        if (p.feature("b") == null) return "Hand-set first guess";
        if (p.feature("x") != null) return "Evidence incl. perennial topics (2.4)";
        if (p.feature("w") != null) return "Evidence weighed by its record (2.3)";
        return p.feature("g") == null ? "Base rate + evidence (2.0 rules)" : "Record blended with first guess (2.1)";
    }

    /**
     * Skill on the comparable predictions, split by how each probability was set. A track record holds
     * predictions made under every version Cassandra has run, so this shows which method the score reflects.
     */
    static void printByMethod(Accuracy a) {
        if (a.comparable().isEmpty()) return;
        Map<String, Double> base = baseRates(a.graded());
        Map<String, List<Pred>> by = new TreeMap<>();
        for (Pred p : a.comparable()) by.computeIfAbsent(method(p), k -> new ArrayList<>()).add(p);
        System.out.println("\nBY HOW THE PROBABILITY WAS SET (comparable predictions only)");
        System.out.println("  method                                          count  Cassandra  base rate  skill");
        for (var e : by.entrySet()) {
            List<Pred> ps = e.getValue();
            double c = brier(ps, Pred::p), b = brier(ps, p -> base.get(p.id()));
            System.out.println(String.format(Locale.ROOT, "  %-46s %6d  %9.3f  %9.3f  %s", e.getKey(), ps.size(), c, b,
                    b == 0 ? "n/a" : String.format(Locale.ROOT, "%+.2f", 1 - c / b)));
        }
        System.out.println(wrap("Predictions made under older rules stay in the record. If one method is dragging the "
                + "total down, the newer rows show how she is doing now.", "  "));
    }

    /** Print the accuracy report to the terminal. Reads the result only; computes nothing. */
    static void printAccuracy(Accuracy a) {
        String bar = "=".repeat(WRAP);
        List<Pred> graded = a.graded();
        System.out.println(bar);
        System.out.println(" CASSANDRA - accuracy report");
        System.out.println(bar);
        System.out.println(wrap(String.format(Locale.ROOT, "Data: %s. %d predictions logged: %d graded, %d pending, "
                + "%d void (could not be graded, excluded from all scores).",
                a.dir(), a.logged(), graded.size(), a.pending(), a.voided()), ""));
        if (graded.isEmpty()) {
            System.out.println("\nNothing has been graded yet, so there is nothing to score. Predictions fall due 3 and "
                    + "7 days after they are made.");
            return;
        }
        System.out.println("Graded predictions were resolved between " + resolvedOn(graded.get(0)) + " and "
                + resolvedOn(graded.get(graded.size() - 1)) + ".");
        int nComp = a.comparable().size();

        // ---- headline
        System.out.println("\nTHE SHORT ANSWER");
        if (a.verdict() == Verdict.TOO_EARLY) {
            System.out.println(wrap(String.format(Locale.ROOT, "Too early to judge. Only %d prediction(s) can be "
                    + "compared with the base-rate forecaster so far; a verdict needs %d. (The benchmark needs %d "
                    + "earlier results of a type before it can make a forecast, so the first few of each type are "
                    + "skipped.)%s", nComp, MIN_FOR_VERDICT, BASE_WARMUP,
                    nComp == 0 ? "" : " Provisional skill score: " + num(a.skill(), "%+.2f") + "."), "  "));
        } else {
            String verdict = switch (a.verdict()) {
                case BEATING -> "Cassandra is beating the base-rate forecaster, by more than luck alone would easily "
                        + "explain: her probabilities carry information beyond \"what usually happens\".";
                case WORSE -> "Cassandra is doing WORSE than simply forecasting how often each type of claim usually "
                        + "comes true. Treat her probabilities with suspicion.";
                default -> "Cassandra cannot yet be told apart from the base-rate forecaster: any edge she has is "
                        + "within the range that luck alone could produce.";
            };
            System.out.println(wrap(verdict, "  "));
            System.out.println(wrap(String.format(Locale.ROOT, "Skill score %s over %d comparable predictions "
                    + "(90%% interval %+.2f to %+.2f). 0 means no better than the base rate, 1 would be perfect, "
                    + "below 0 is worse.", num(a.skill(), "%+.2f"), nComp, a.ci()[0], a.ci()[1]), "  "));
            System.out.println(wrap(String.format(Locale.ROOT, "The interval allows for predictions that succeed or "
                    + "fail together. Resampling the %d days she made them on gives %+.2f to %+.2f; resampling the "
                    + "%d stories they were about (each predicted on several days) gives %+.2f to %+.2f. The wider "
                    + "range is used.%s", a.days(), a.ciDay()[0], a.ciDay()[1], a.stories(), a.ciStory()[0],
                    a.ciStory()[1], a.stories() < MIN_STORIES ? " With so few stories even that is rough: the true "
                    + "uncertainty may be wider still." : ""), "  "));
        }

        // ---- scores against benchmarks
        System.out.println("\nBRIER SCORES (lower is better; 0 is perfect)");
        System.out.println("  All " + graded.size() + " graded predictions:");
        System.out.println(String.format(Locale.ROOT, "    Cassandra (issued probabilities)    %.3f", a.bCass()));
        System.out.println(String.format(Locale.ROOT, "    Cassandra before recalibration      %.3f", a.bRaw()));
        System.out.println(String.format(Locale.ROOT, "    Coin flip (always 50%%)              %.3f", a.bCoin()));
        if (nComp > 0) {
            System.out.println("  The " + nComp + " predictions the base-rate forecaster could also make:");
            System.out.println(String.format(Locale.ROOT, "    Cassandra                           %.3f", a.cCass()));
            System.out.println(String.format(Locale.ROOT, "    Base-rate forecaster                %.3f", a.cBase()));
        }
        if (a.recalibrated() == 0)
            System.out.println(wrap("No graded prediction has been recalibrated yet, so the first two lines are the same.", "  "));
        else
            System.out.println(wrap(String.format(Locale.ROOT, "Recalibration changed %d of the %d graded predictions "
                    + "and %s her score (%.3f -> %.3f).", a.recalibrated(), graded.size(),
                    a.bCass() < a.bRaw() ? "improved" : a.bCass() > a.bRaw() ? "worsened" : "did not change",
                    a.bRaw(), a.bCass()), "  "));

        // ---- by type
        System.out.println("\nBY PREDICTION TYPE");
        System.out.println("  type             graded  came true  avg forecast   Brier   skill vs base rate");
        for (TypeRow t : a.types()) {
            String sk = Double.isNaN(t.skill()) ? "n/a"
                    : String.format(Locale.ROOT, "%+.2f (on %d)", t.skill(), t.comparable());
            System.out.println(String.format(Locale.ROOT, "  %-16s %6d  %8.0f%%  %11.0f%%   %.3f   %s",
                    t.key(), t.n(), 100 * t.hitRate(), 100 * t.avgForecast(), t.brier(), sk));
        }
        System.out.println(wrap("A type that comes true almost every time is easy to score well on; the skill column "
                + "shows whether Cassandra does better than simply knowing that.", "  "));

        // ---- by method
        printByMethod(a);
        printTopics(a);
        printEvidence(a.graded());

        // ---- reliability
        System.out.println("\nRELIABILITY (when she says X%, does it happen X% of the time?)");
        System.out.println("  forecast  graded  avg forecast  came true  verdict");
        for (Bin b : a.bins()) {
            String range = String.format(Locale.ROOT, "%-8s",
                    String.format(Locale.ROOT, "%.0f-%.0f%%", b.lo() * 100, b.hi() * 100));
            if (b.n() == 0) {
                System.out.println(String.format(Locale.ROOT, "  %s  %6d", range, 0));
                continue;
            }
            System.out.println(String.format(Locale.ROOT, "  %s  %6d  %11.0f%%  %8.0f%%  %s",
                    range, b.n(), b.avgForecast() * 100, b.observed() * 100, b.verdict()));
        }

        // ---- over time
        System.out.println("\nBRIER SCORE BY WEEK (week starting, by date graded)");
        System.out.println("  week of      graded  Cassandra  before recal  Cassandra vs base rate");
        List<WeekRow> weeks = a.weeks();
        for (WeekRow w : weeks.subList(Math.max(0, weeks.size() - 12), weeks.size())) {
            String br = w.comparable() == 0 ? "n/a" : String.format(Locale.ROOT, "%.3f vs %.3f (on %d)",
                    w.compBrier(), w.compBase(), w.comparable());
            System.out.println(String.format(Locale.ROOT, "  %s  %6d  %9.3f  %12.3f  %s", w.week(), w.n(),
                    w.brier(), w.brierRaw(), br));
        }
        if (weeks.size() > 12) System.out.println("  (showing the last 12 weeks)");

        System.out.println("\n" + wrap("HOW TO READ THIS: the base-rate forecaster is the opponent that matters. For each "
                + "prediction it simply forecasts how often that type of claim had come true so far, using only "
                + "results known at the time. Beating a coin flip is easy when most claims are usually true; beating "
                + "the base rate means Cassandra's reading of the news is adding something.", ""));
    }

    // ------------------------------------------------------------------ trend model

    /** Earliest earlier run within the look-back window on which this story was in the top 10, or null. */
    static LocalDate firstSeen(List<HistRow> history, String term) {
        LocalDate from = TODAY.minusDays(HISTORY_DAYS);
        return history.stream()
                .filter(r -> r.term().equals(term) && r.date().isBefore(TODAY) && !r.date().isBefore(from))
                .map(HistRow::date).min(Comparator.naturalOrder()).orElse(null);
    }

    /**
     * Daily (days-from-today, share) observations for the trend fit, starting from the day the story first
     * appeared. Earlier days are left out: counting them as zero would make every new story look like a
     * steep riser. After it first appears, a day it drops out of the top 10 still counts as a negligible
     * share, because that drop is real.
     */
    static List<double[]> trendPoints(List<HistRow> history, String term, double shareNow) {
        List<double[]> pts = new ArrayList<>();
        LocalDate first = firstSeen(history, term);
        if (first != null) {
            List<LocalDate> dates = history.stream().map(HistRow::date)
                    .filter(d -> d.isBefore(TODAY) && !d.isBefore(first)).distinct().sorted().toList();
            for (LocalDate d : dates) {
                Optional<HistRow> row = history.stream()
                        .filter(r -> r.date().equals(d) && r.term().equals(term)).findFirst();
                pts.add(new double[]{ChronoUnit.DAYS.between(TODAY, d), row.map(HistRow::share).orElse(0.0)});
            }
        }
        pts.add(new double[]{0, shareNow});
        return pts;
    }

    /** Least-squares line through the trend points, or null with fewer than 3 days of data. */
    static Forecast fit(List<double[]> pts) {
        int n = pts.size();
        if (n < 3) return null;

        double xbar = pts.stream().mapToDouble(p -> p[0]).average().orElse(0);
        double ybar = pts.stream().mapToDouble(p -> p[1]).average().orElse(0);
        double sxx = 0, sxy = 0;
        for (double[] p : pts) { sxx += (p[0] - xbar) * (p[0] - xbar); sxy += (p[0] - xbar) * (p[1] - ybar); }
        if (sxx == 0) return null;
        double slope = sxy / sxx, a = ybar - slope * xbar;
        double sse = 0;
        for (double[] p : pts) { double e = p[1] - (a + slope * p[0]); sse += e * e; }
        double sd = Math.max(0.02, Math.sqrt(sse / (n - 2)));
        return new Forecast(n, slope, a, sd, xbar, sxx);
    }

    // ------------------------------------------------------------------ settings (cassandra.properties)

    static final String CONFIG = "cassandra.properties";

    /** Everything a data folder can configure. Each run loads its folder's settings first. */
    record Settings(List<String> feeds, int minArticles, int predictedStories, double rankPenalty,
                    int historyDays, int minForCalibration, int graceDays, int topicSlots) {
        static Settings defaults() { return new Settings(DEFAULT_FEEDS, 8, 3, 0.07, 14, 5, 2, 1); }

        /** Use these settings for the runs that follow. */
        void apply() {
            MIN_ARTICLES = minArticles;
            PREDICTED_STORIES = predictedStories;
            RANK_PENALTY = rankPenalty;
            HISTORY_DAYS = historyDays;
            MIN_FOR_CALIBRATION = minForCalibration;
            GRACE_DAYS = graceDays;
            TOPIC_SLOTS = topicSlots;
        }
    }

    /** The folder's settings, or the defaults for anything it does not set (or sets out of range). */
    static Settings loadSettings(Path dir) {
        Settings d = Settings.defaults();
        Path f = dir.resolve(CONFIG);
        if (!Files.exists(f)) return d;
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            p.load(in);
        } catch (IOException e) {
            System.out.println("Could not read " + f + " (" + e.getMessage() + "); using default settings.");
            return d;
        }
        List<String> feeds = p.stringPropertyNames().stream().filter(k -> k.matches("feed\\.\\d+"))
                .sorted(Comparator.comparingInt(k -> Integer.parseInt(k.substring(5))))
                .map(k -> p.getProperty(k).trim()).filter(u -> !u.isEmpty()).toList();
        return new Settings(feeds.isEmpty() ? d.feeds() : feeds,
                (int) setting(p, "min.articles", d.minArticles(), 3, 50),
                (int) setting(p, "predicted.stories", d.predictedStories(), 1, 5),
                setting(p, "rank.penalty", d.rankPenalty(), 0, 0.2),
                (int) setting(p, "history.days", d.historyDays(), 3, 60),
                (int) setting(p, "calibration.min", d.minForCalibration(), 2, 50),
                (int) setting(p, "grace.days", d.graceDays(), 0, 7),
                (int) setting(p, "topic.slots", d.topicSlots(), 0, 5));
    }

    static double setting(Properties p, String key, double def, double lo, double hi) {
        String v = p.getProperty(key);
        if (v == null) return def;
        try {
            double x = Double.parseDouble(v.trim());
            if (x >= lo && x <= hi) return x;
        } catch (NumberFormatException ignored) { /* reported below */ }
        System.out.println(CONFIG + ": ignoring " + key + "=" + v.trim() + " (must be a number from "
                + plain(lo) + " to " + plain(hi) + "); using " + plain(def) + ".");
        return def;
    }

    /** 0.07 rather than 0.07000, 2 rather than 2.0. */
    static String plain(double x) {
        return java.math.BigDecimal.valueOf(x).stripTrailingZeros().toPlainString();
    }

    static void saveSettings(Path dir, Settings s) throws IOException {
        Files.createDirectories(dir);
        List<String> out = new ArrayList<>(List.of(
                "# Cassandra settings for this data folder. Every run (including scheduled ones) reads this file.",
                "# Edit it here or in the window's Settings tab. Delete it to go back to the defaults.",
                "",
                "# News feeds (RSS 2.0). Feeds given on the command line take priority over these."));
        for (int i = 0; i < s.feeds().size(); i++) out.add("feed." + (i + 1) + "=" + s.feeds().get(i));
        out.addAll(List.of("",
                "# A run with fewer headlines than this stops without saving (3-50)",
                "min.articles=" + s.minArticles(),
                "# How many of the day's leading stories get predictions (1-5)",
                "predicted.stories=" + s.predictedStories(),
                "# Starting 'still in the top 5' probability is lowered by this much per rank below first (0-0.2)",
                "rank.penalty=" + String.format(Locale.ROOT, "%.2f", s.rankPenalty()),
                "# Days of history the coverage trend is fitted over (3-60)",
                "history.days=" + s.historyDays(),
                "# Graded results after which a type's record counts as much as her first guess (2-50)",
                "calibration.min=" + s.minForCalibration(),
                "# Days after its due date that a prediction can still be graded; later, it is voided (0-7)",
                "grace.days=" + s.graceDays(),
                "# How many perennial topics (in the news almost every day) may take prediction slots (0-5)",
                "topic.slots=" + s.topicSlots()));
        writeAtomically(dir.resolve(CONFIG), out);
    }

    // ------------------------------------------------------------------ headline archive and replay

    static final String ARCHIVE = "archive";

    /** One archived run: its date, the moment it ran (article ages are measured from it), and its headlines. */
    record ArchiveDay(LocalDate date, Instant ran, List<Article> articles) {}

    /**
     * Keep the exact headlines a saving run analysed, in archive/YYYY-MM-DD.tsv: a "#ran" line with the run's
     * time, then one line per headline (source, published, title, body, link). Re-running a day replaces it.
     */
    static void saveArchive(Path dir, List<Article> articles) throws IOException {
        Path a = dir.resolve(ARCHIVE);
        Files.createDirectories(a);
        List<String> out = new ArrayList<>();
        out.add("#ran\t" + NOW);
        for (Article x : articles)
            out.add(String.join("\t", cell(x.source()), x.published().toString(), cell(x.title()), cell(x.body()),
                    cell(x.link())));
        writeAtomically(a.resolve(TODAY + ".tsv"), out);
    }

    /** The folder's archived days, oldest first. */
    static List<Path> archiveFiles(Path dir) {
        Path a = dir.resolve(ARCHIVE);
        if (!Files.isDirectory(a)) return List.of();
        try (var s = Files.list(a)) {
            return s.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}\\.tsv")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    static ArchiveDay loadArchiveDay(Path f) throws IOException {
        LocalDate date = LocalDate.parse(f.getFileName().toString().substring(0, 10));
        Instant ran = date.atTime(12, 0).toInstant(ZoneOffset.UTC);
        List<Article> articles = new ArrayList<>();
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            String[] c = line.split("\t", -1);
            if (c[0].equals("#ran")) { ran = Instant.parse(c[1]); continue; }
            if (c.length < 5) continue;
            articles.add(new Article(c[0], c[2], c[3], Instant.parse(c[1]), c[4]));
        }
        return new ArchiveDay(date, ran, articles);
    }

    /**
     * Re-run the forecaster over src's archived days, in date order, saving into out with the given settings.
     * Each day runs as it originally did (same date, same run time, same headlines), so with the original
     * settings a replay reproduces the original track record. Returns the number of days run.
     */
    static int replay(Path src, Path out, Settings s, java.util.function.Consumer<String> say,
                      java.util.function.BooleanSupplier stop) throws IOException {
        List<Path> files = archiveFiles(src);
        LocalDate today = TODAY;
        Instant now = NOW;
        s.apply();
        int n = 0;
        try {
            for (Path f : files) {
                if (stop.getAsBoolean()) break;
                ArchiveDay d = loadArchiveDay(f);
                TODAY = d.date();
                NOW = d.ran();
                FORMS.clear();
                String day = d.date().format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK));
                if (d.articles().size() < MIN_ARTICLES) {
                    say.accept(day + ": " + d.articles().size() + " headlines, fewer than the " + MIN_ARTICLES
                            + " needed; skipped.");
                    continue;
                }
                RunResult r = forecastRun(d.articles(), out, true, false);
                say.accept(r == null ? day + ": no story had enough coverage."
                        : String.format(Locale.ROOT, "%s: %d headlines, top story \"%s\"; %d predictions made, %d "
                        + "graded.", day, r.headlines(), r.lead().label(), r.added(), r.gradedNow().size()));
                n++;
            }
        } finally {
            TODAY = today;
            NOW = now;
        }
        return n;
    }

    /** One line summing up a track record, for comparing two of them. */
    static String compareLine(Accuracy a) {
        if (a == null || a.graded().isEmpty()) return "nothing graded yet.";
        String s = String.format(Locale.ROOT, "%d graded, %.0f%% came true against an average forecast of %.0f%%, "
                + "Brier %.3f, skill vs base rate ", a.graded().size(),
                100 * a.graded().stream().mapToDouble(Cassandra::outcome).average().orElse(0),
                100 * a.graded().stream().mapToDouble(Pred::p).average().orElse(0), a.bCass());
        return s + (a.ci() == null ? num(a.skill(), "%+.2f") + " (provisional)"
                : String.format(Locale.ROOT, "%+.2f (90%% interval %+.2f to %+.2f)", a.skill(), a.ci()[0], a.ci()[1]))
                + ".";
    }

    static boolean holdsTrackRecord(Path dir) {
        return Files.exists(dir.resolve("history.tsv")) || Files.exists(dir.resolve("predictions.tsv"));
    }

    /** --replay=SRC [--data=OUT] */
    static void replayCommand(Path src, Path out) throws IOException {
        List<Path> files = archiveFiles(src);
        if (files.isEmpty()) {
            System.out.println("No archived headlines in " + src.resolve(ARCHIVE).toAbsolutePath().normalize()
                    + ". Cassandra archives the headlines of every saving run from version 2.0 on, so there is "
                    + "nothing to replay yet.");
            return;
        }
        Path s = src.toAbsolutePath().normalize();
        if (out == null) out = s.resolveSibling(s.getFileName() + "-replay");
        if (out.toAbsolutePath().normalize().equals(s) || holdsTrackRecord(out)) {
            System.out.println(wrap("Not replaying into " + out.toAbsolutePath().normalize() + ": it already holds a "
                    + "track record, and replaying into it would mix two. Delete it, or choose an empty folder with "
                    + "--data=DIR.", ""));
            return;
        }
        boolean own = Files.exists(out.resolve(CONFIG));
        Settings settings = own ? loadSettings(out) : loadSettings(src);
        String bar = "=".repeat(WRAP);
        System.out.println(bar);
        System.out.println(" CASSANDRA - replay of " + files.size() + " archived days");
        System.out.println(bar);
        System.out.println("From: " + s.resolve(ARCHIVE));
        System.out.println("Into: " + out.toAbsolutePath().normalize());
        System.out.println(wrap("Settings: " + (own ? "from " + out.resolve(CONFIG).toAbsolutePath().normalize()
                : (Files.exists(src.resolve(CONFIG)) ? "copied from " + s.resolve(CONFIG) : "the defaults")
                + ". To test other settings, put a cassandra.properties in the output folder first."), ""));
        System.out.println();
        int n = replay(src, out, settings, System.out::println, () -> false);
        if (own) { /* the output folder already has its settings file */ }
        else if (Files.exists(src.resolve(CONFIG))) saveSettings(out, settings);   // keep a record of what was used
        System.out.println("\nReplayed " + n + " of " + files.size() + " days.\n");
        Accuracy a = loadAccuracy(out);
        if (a != null) printAccuracy(a);
        Accuracy orig = holdsTrackRecord(src) ? loadAccuracy(src) : null;
        if (orig != null) {
            System.out.println("\nCOMPARED WITH THE ORIGINAL RUNS");
            System.out.println(wrap("Original (" + s + "): " + compareLine(orig), "  "));
            System.out.println(wrap("This replay: " + compareLine(a), "  "));
            System.out.println(wrap("With the same settings and a complete archive these match exactly. With different "
                    + "settings, compare the skill scores: if their intervals overlap, the difference may be luck.", "  "));
        }
    }

    // ------------------------------------------------------------------ publishing (--publish)

    static final String REPO_URL = "http://github.com/RDMachinery/Cassandra";
    static final String SINCE = "since.txt";

    /**
     * Write a static website for the data folder into site: index.html (today's forecasts, the scorecard and
     * charts), feed.xml (RSS, one item per day of forecasts), predictions.csv (every prediction ever made) and
     * predictions.sha256 (its fingerprint). since.txt records the first day of publication, so accuracy can be
     * shown separately from then on. Nothing is sent anywhere: put the folder online yourself (e.g. GitHub Pages).
     */
    static void publish(Path data, Path site, boolean demo, String siteUrl) throws IOException {
        Files.createDirectories(site);
        List<Pred> preds = Files.exists(data.resolve("predictions.tsv")) ? loadPreds(data) : new ArrayList<>();
        preds.sort(Comparator.comparing(Pred::made).thenComparing(Pred::id));
        Latest latest = loadLatest(data);
        Accuracy acc = computeAccuracy(preds, data);
        // label demo data even if --demo wasn't given: its headlines come from the synthetic demo wires
        demo |= latest != null && latest.stories().stream().flatMap(s -> s.headlines().stream())
                .anyMatch(a -> a.source().startsWith("demo-wire"));

        LocalDate since;
        Path sf = site.resolve(SINCE);
        try {
            since = LocalDate.parse(Files.readString(sf).trim());
        } catch (IOException | RuntimeException e) {
            since = latest != null ? latest.date() : TODAY;
            Files.writeString(sf, since + "\n");
        }
        LocalDate first = since;
        Accuracy accSince = computeAccuracy(preds.stream().filter(p -> !p.made().isBefore(first)).toList(), data);

        writePredictionsCsv(site.resolve("predictions.csv"), preds);
        String hash = sha256(site.resolve("predictions.csv"));
        writeAtomically(site.resolve("predictions.sha256"), List.of(hash + "  predictions.csv"));
        writeAtomically(site.resolve("feed.xml"), List.of(feedXml(preds, latest, demo, siteUrl)));
        writeAtomically(site.resolve("index.html"), List.of(siteHtml(preds, latest, acc, accSince, since, hash, demo)));
        System.out.println(wrap(String.format(Locale.ROOT, "Published to %s: index.html, feed.xml and predictions.csv "
                + "(%d predictions, SHA-256 %s...). Commit and push the folder to put it online.",
                site.toAbsolutePath().normalize(), preds.size(), hash.substring(0, 12)), ""));
    }

    static String sha256(Path f) throws IOException {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f));
            StringBuilder s = new StringBuilder();
            for (byte b : d) s.append(String.format("%02x", b));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** Wilson score interval for a proportion (z = 1.645 gives 90%). */
    static double[] wilsonInterval(double obs, int n, double z) {
        double z2 = z * z, d = 1 + z2 / n;
        double centre = (obs + z2 / (2 * n)) / d;
        double half = z * Math.sqrt(obs * (1 - obs) / n + z2 / (4.0 * n * n)) / d;
        return new double[]{Math.max(0, centre - half), Math.min(1, centre + half)};
    }

    static final DateTimeFormatter WEB_DAY = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.UK);

    /** A short line for a prediction with its due date ("Still in the top 5 on Sat 7 Nov"). */
    static String webClaim(Pred p) {
        return claim(p) + " on " + p.due().format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK));
    }

    static String feedXml(List<Pred> preds, Latest latest, boolean demo, String siteUrl) {
        Map<LocalDate, List<Pred>> byDay = new TreeMap<>(Comparator.reverseOrder());
        for (Pred p : preds) byDay.computeIfAbsent(p.made(), k -> new ArrayList<>()).add(p);
        DateTimeFormatter rfc = DateTimeFormatter.RFC_1123_DATE_TIME;
        StringBuilder x = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<rss version=\"2.0\">\n<channel>\n");
        x.append("<title>Cassandra: news coverage forecasts").append(demo ? " (DEMO DATA)" : "").append("</title>\n")
                .append("<link>").append(esc(siteUrl)).append("</link>\n")
                .append("<description>Dated, probabilistic predictions about which stories will lead the news, "
                        + "graded automatically and scored against a coin flip and a base-rate forecaster.")
                .append(demo ? " These come from synthetic demo headlines, not real news." : "").append("</description>\n")
                .append("<language>en-gb</language>\n")
                .append("<lastBuildDate>").append(rfc.format(NOW.atZone(ZoneOffset.UTC))).append("</lastBuildDate>\n");
        int n = 0;
        for (var e : byDay.entrySet()) {
            if (n++ >= 30) break;
            LocalDate d = e.getKey();
            Instant when = latest != null && latest.date().equals(d) ? latest.ranAt()
                    : d.atTime(12, 0).toInstant(ZoneOffset.UTC);
            StringBuilder body = new StringBuilder("<ul>");
            for (Pred p : e.getValue())
                body.append("<li>").append(esc(statement(p))).append(" <b>").append(pct(p.p())).append("</b>")
                        .append(p.outcome().equals("PENDING") ? "" : " — " + esc(outcomeText(p).toLowerCase(Locale.ROOT)))
                        .append("</li>");
            body.append("</ul>");
            x.append("<item>\n<title>Forecasts made on ").append(d.format(WEB_DAY)).append(": ")
                    .append(e.getValue().size()).append(" predictions</title>\n")
                    .append("<link>").append(esc(siteUrl)).append("</link>\n")
                    .append("<guid isPermaLink=\"false\">cassandra-forecasts-").append(d).append("</guid>\n")
                    .append("<pubDate>").append(rfc.format(when.atZone(ZoneOffset.UTC))).append("</pubDate>\n")
                    .append("<description><![CDATA[").append(body.toString().replace("]]>", "]]&gt;"))
                    .append("]]></description>\n</item>\n");
        }
        return x.append("</channel>\n</rss>").toString();
    }

    static String siteHtml(List<Pred> preds, Latest latest, Accuracy acc, Accuracy accSince, LocalDate since,
                           String hash, boolean demo) {
        Map<String, Pred> byId = new HashMap<>();
        for (Pred p : preds) byId.put(p.id(), p);
        StringBuilder h = new StringBuilder();
        h.append("""
                <!doctype html>
                <html lang="en-GB">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Cassandra news forecasts</title>
                <meta name="description" content="Dated, probabilistic predictions about which stories will lead the news, graded automatically and scored honestly.">
                <link rel="alternate" type="application/rss+xml" title="Cassandra forecasts" href="feed.xml">
                <style>
                :root { --bg:#f7f7f5; --card:#ffffff; --ink:#1f2937; --muted:#6b7280; --line:#e5e7eb; --accent:#2563eb;
                  --accent-soft:#dbe7fd; --good:#1e7b3a; --bad:#b42318; --warn-bg:#f9eeda; --warn:#8a5a00; --bar:#e8eaee;
                  --good-bg:#e5f4e4; --bad-bg:#fbebeb; --grey-bg:#f0efec; }
                @media (prefers-color-scheme: dark) { :root { --bg:#14161a; --card:#1d2026; --ink:#e7e9ee; --muted:#9aa1ad;
                  --line:#2d323b; --accent:#6b9bf5; --accent-soft:#25344f; --good:#5cc27a; --bad:#f07a6e; --warn-bg:#3a2f16;
                  --warn:#f0c46b; --bar:#2d323b; --good-bg:#17301f; --bad-bg:#3a1d1b; --grey-bg:#262a31; } }
                * { box-sizing: border-box; }
                body { margin:0; background:var(--bg); color:var(--ink); font: 16px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; }
                main { max-width: 980px; margin: 0 auto; padding: 24px 16px 48px; }
                h1 { font-size: 1.9rem; margin: 0 0 4px; } h2 { font-size: 1.25rem; margin: 0 0 12px; } h3 { font-size: 1.05rem; margin: 0; }
                .sub, .muted { color: var(--muted); } .small { font-size: .875rem; }
                .card { background: var(--card); border: 1px solid var(--line); border-radius: 10px; padding: 18px 20px; margin: 16px 0; }
                .demo { background: var(--warn-bg); color: var(--warn); border-radius: 10px; padding: 12px 16px; margin: 16px 0; font-weight: 600; }
                .verdict { border-radius: 10px; padding: 14px 18px; margin: 0 0 14px; }
                .verdict b { font-size: 1.2rem; display: block; }
                .v-good { background: var(--good-bg); } .v-good b { color: var(--good); }
                .v-bad { background: var(--bad-bg); } .v-bad b { color: var(--bad); }
                .v-mid { background: var(--warn-bg); } .v-mid b { color: var(--warn); }
                .v-early { background: var(--grey-bg); }
                .tiles { display: grid; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr)); gap: 12px; }
                .tile { border: 1px solid var(--line); border-radius: 8px; padding: 10px 12px; }
                .tile .v { font-size: 1.6rem; font-weight: 700; }
                .grid2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 16px; }
                .story { border-top: 1px solid var(--line); padding: 14px 0; } .story:first-of-type { border-top: 0; padding-top: 4px; }
                .badge { font-size: .75rem; font-weight: 600; background: var(--accent-soft); color: var(--accent); border-radius: 4px; padding: 1px 6px; margin-left: 6px; vertical-align: middle; }
                .pred { display: grid; grid-template-columns: 1fr 120px 92px; gap: 10px; align-items: center; padding: 3px 0; }
                .bar { height: 8px; background: var(--bar); border-radius: 4px; position: relative; }
                .bar i { position: absolute; left: 0; top: 0; bottom: 0; background: var(--accent); border-radius: 4px; }
                .pct { font-weight: 700; font-variant-numeric: tabular-nums; }
                .st { font-size: .85rem; } .st-true { color: var(--good); } .st-false { color: var(--bad); } .st-other { color: var(--muted); }
                ul.heads { margin: 8px 0 0; padding-left: 18px; } ul.heads li { margin: 2px 0; }
                a { color: var(--accent); }
                table { width: 100%; border-collapse: collapse; font-size: .9rem; }
                th, td { text-align: left; padding: 6px 8px; border-bottom: 1px solid var(--line); vertical-align: top; }
                th { color: var(--muted); font-weight: 600; } td.num, th.num { text-align: right; font-variant-numeric: tabular-nums; }
                svg { width: 100%; height: auto; display: block; } svg text { fill: var(--muted); font: 11px system-ui, sans-serif; }
                code { font-size: .85em; word-break: break-all; }
                footer { color: var(--muted); font-size: .875rem; margin-top: 28px; }
                @media (max-width: 560px) { .pred { grid-template-columns: 1fr 70px; } .pred .st { grid-column: 1 / -1; margin-top: -4px; } h1 { font-size: 1.5rem; } }
                </style>
                </head>
                <body><main>
                """);
        h.append("<header><h1>Cassandra</h1><p class=\"sub\">A news forecaster that commits to dated predictions about which "
                + "stories will lead the news, grades them automatically, and keeps an honest score.</p>");
        h.append("<p class=\"small muted\">").append(latest != null ? "Latest run: " + esc(latest.date().format(LONG_UK)) + ". " : "")
                .append("Page generated ").append(esc(NOW.atZone(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern(
                        "d MMM yyyy HH:mm", Locale.UK)))).append(" UTC. Published since ").append(esc(since.format(WEB_DAY)))
                .append(".</p></header>");
        if (demo)
            h.append("<div class=\"demo\">Demo data: these forecasts come from Cassandra's synthetic demo headlines, not real "
                    + "news. They show what the page looks like, nothing more.</div>");

        // ---- scorecard
        h.append("<section class=\"card\"><h2>How accurate is she?</h2>");
        String vClass, vHead, vText;
        switch (acc.verdict()) {
            case BEATING -> { vClass = "v-good"; vHead = "Beating the base rate";
                vText = "Her probabilities carry information beyond “what usually happens”, by more than luck alone would easily explain."; }
            case WORSE -> { vClass = "v-bad"; vHead = "Worse than the base rate";
                vText = "Simply forecasting how often each type of claim usually comes true would do better. Treat her probabilities with suspicion."; }
            case UNCLEAR -> { vClass = "v-mid"; vHead = "No clear edge over the base rate";
                vText = "Any difference between her and the base-rate forecaster is within what luck alone could produce."; }
            default -> { vClass = "v-early"; vHead = "Too early to judge";
                vText = (acc.comparable().isEmpty() ? "No predictions can be compared with the base-rate forecaster yet" : "Only " + acc.comparable().size() + " predictions can be compared with the base-rate forecaster so far") + "; a verdict needs " + MIN_FOR_VERDICT + "."; }
        }
        h.append("<div class=\"verdict ").append(vClass).append("\"><b>").append(vHead).append("</b>").append(esc(vText));
        if (acc.ci() != null)
            h.append(String.format(Locale.ROOT, " Skill score %+.2f over %d comparable predictions (90%% interval %+.2f to %+.2f).",
                    acc.skill(), acc.comparable().size(), acc.ci()[0], acc.ci()[1]));
        h.append("</div><div class=\"tiles\">");
        tile(h, "Predictions graded", String.valueOf(acc.graded().size()), acc.pending() + " pending, " + acc.voided() + " void");
        tile(h, "Brier score", acc.graded().isEmpty() ? "–" : String.format(Locale.ROOT, "%.3f", acc.bCass()),
                "0 is perfect; lower is better");
        tile(h, "A coin flip would score", "0.250", "always saying 50%");
        tile(h, "Skill vs base rate", num(acc.skill(), "%+.2f"), acc.ci() == null ? "provisional" : "above 0 beats the base rate");
        h.append("</div>");
        h.append("<p class=\"small muted\">The base-rate forecaster is the opponent that matters: for each prediction it simply "
                + "says how often that type of claim had come true so far. Beating a coin flip is easy when most claims are "
                + "usually true; beating the base rate means her reading of the news adds something.</p>");
        h.append("<p class=\"small\"><b>Since publication</b> (").append(esc(since.format(WEB_DAY))).append("): ")
                .append(esc(compareLine(accSince))).append(" Shown separately because once forecasts are public they can, "
                        + "in principle, influence the coverage they predict.</p></section>");

        // ---- latest forecasts
        h.append("<section class=\"card\"><h2>Latest forecasts</h2>");
        if (latest == null)
            h.append("<p class=\"muted\">No run has been saved yet.</p>");
        else {
            h.append("<p class=\"small muted\">From the run on ").append(esc(latest.date().format(WEB_DAY))).append(", which read ")
                    .append(latest.headlines()).append(" headlines. Each bar is her probability that the claim comes true.</p>");
            for (SnapStory s : latest.stories()) {
                h.append("<div class=\"story\"><h3>").append(s.rank()).append(". ").append(esc(s.label()))
                        .append(s.isNew() ? "<span class=\"badge\">new today</span>" : "").append("</h3>")
                        .append("<p class=\"small muted\" style=\"margin:2px 0 8px\">")
                        .append(String.format(Locale.ROOT, "%.0f%% of headlines · %d articles · tone %s · momentum %s",
                                s.share() * 100, s.articles(), s.tone().name().toLowerCase(Locale.ROOT), esc(s.momentum())))
                        .append("</p>");
                for (String id : latest.predictionIds()) {
                    Pred p = byId.get(id);
                    if (p == null || !p.term().equals(s.term())) continue;
                    String st = p.outcome().equals("TRUE") ? "st-true" : p.outcome().equals("FALSE") ? "st-false" : "st-other";
                    h.append("<div class=\"pred\" title=\"").append(esc(statement(p))).append("\"><span>").append(esc(webClaim(p)))
                            .append("</span><span style=\"display:flex;align-items:center;gap:8px\"><span class=\"bar\" style=\"flex:1\"><i style=\"width:")
                            .append(String.format(Locale.ROOT, "%.0f", p.p() * 100)).append("%\"></i></span><span class=\"pct\">")
                            .append(pct(p.p())).append("</span></span><span class=\"st ").append(st).append("\">")
                            .append(outcomeText(p)).append("</span></div>");
                }
                List<SnapArticle> links = s.headlines().stream()
                        .filter(a -> a.link().startsWith("https://") || a.link().startsWith("http://")).limit(3).toList();
                if (!links.isEmpty()) {
                    h.append("<ul class=\"heads small\">");
                    for (SnapArticle a : links)
                        h.append("<li><a href=\"").append(esc(a.link())).append("\" rel=\"nofollow noopener\">").append(esc(a.title()))
                                .append("</a> <span class=\"muted\">(").append(esc(a.source())).append(")</span></li>");
                    h.append("</ul>");
                }
                h.append("</div>");
            }
        }
        h.append("</section>");

        // ---- charts
        if (!acc.graded().isEmpty()) {
            h.append("<section class=\"grid2\"><div class=\"card\" style=\"margin:0\"><h2>When she says X%, does it happen X% of the time?</h2>")
                    .append(reliabilitySvg(acc))
                    .append("<p class=\"small muted\">One dot per band of forecasts; on the dashed diagonal is perfectly "
                            + "calibrated. Bars show a 90% range for the true rate; bigger dots hold more predictions.</p></div>")
                    .append("<div class=\"card\" style=\"margin:0\"><h2>Brier score by week</h2>").append(weeklySvg(acc))
                    .append("<p class=\"small muted\">Lower is better. Blue: Cassandra. Grey: the base-rate forecaster, on the "
                            + "same predictions. Dashed: Cassandra before recalibration. Dotted: a coin flip.</p></div></section>");
        }

        // ---- recently graded
        List<Pred> recent = preds.stream().filter(Pred::graded)
                .sorted(Comparator.comparing(Cassandra::resolvedOn).reversed().thenComparing(Pred::id)).limit(20).toList();
        if (!recent.isEmpty()) {
            h.append("<section class=\"card\"><h2>Recently graded</h2><table><tr><th>Graded</th><th>Prediction</th>"
                    + "<th class=\"num\">Forecast</th><th>Outcome</th></tr>");
            for (Pred p : recent)
                h.append("<tr><td>").append(esc(resolvedOn(p).format(DateTimeFormatter.ofPattern("d MMM", Locale.UK))))
                        .append("</td><td>").append(esc(statement(p))).append("</td><td class=\"num\">").append(pct(p.p()))
                        .append("</td><td class=\"").append(p.outcome().equals("TRUE") ? "st-true" : "st-false").append("\">")
                        .append(outcomeText(p)).append("</td></tr>");
            h.append("</table><p class=\"small muted\">Every prediction, graded or not, is in <a href=\"predictions.csv\">predictions.csv</a>.</p></section>");
        }

        // ---- verification
        h.append("<section class=\"card\"><h2>Check it yourself</h2><ul>")
                .append("<li><a href=\"predictions.csv\">predictions.csv</a>: every prediction Cassandra has made, with its "
                        + "probability, due date and outcome.</li>")
                .append("<li>Its SHA-256 fingerprint is <code>").append(hash).append("</code> (also in "
                        + "<a href=\"predictions.sha256\">predictions.sha256</a>). Check a downloaded copy with "
                        + "<code>shasum -a 256 -c predictions.sha256</code>.</li>")
                .append("<li><a href=\"feed.xml\">RSS feed</a>: one item per day of forecasts.</li>")
                .append("<li>When this site is published from a git repository, its commit history is a public, dated record "
                        + "of every day's forecasts, so they can't be edited after the fact without it showing.</li></ul></section>");

        h.append("<footer><p><b>What this is, and isn't.</b> Cassandra predicts news <i>coverage</i> (which stories will be in "
                + "the headlines, how big they will be, what tone they will have), not the events themselves. Her probabilities "
                + "start as educated guesses and are only as good as the scorecard above shows. Do not use them for financial, "
                + "political or safety decisions.</p><p>Free and open source: <a href=\"").append(REPO_URL).append("\">")
                .append(REPO_URL.replace("http://", "")).append("</a>. Written by Mario Gianota. MIT License.</p></footer>");
        h.append("</main></body></html>");
        return h.toString();
    }

    static final DateTimeFormatter LONG_UK = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.UK);

    static void tile(StringBuilder h, String title, String value, String caption) {
        h.append("<div class=\"tile\"><div class=\"small muted\">").append(esc(title)).append("</div><div class=\"v\">")
                .append(esc(value)).append("</div><div class=\"small muted\">").append(esc(caption)).append("</div></div>");
    }

    static String reliabilitySvg(Accuracy a) {
        int x0 = 52, y0 = 12, size = 274, x1 = x0 + size, y1 = y0 + size;
        StringBuilder s = new StringBuilder("<svg viewBox=\"0 0 340 336\" role=\"img\" aria-label=\"Reliability diagram\">");
        for (int t = 0; t <= 100; t += 20) {
            double x = x0 + size * t / 100.0, y = y1 - size * t / 100.0;
            s.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"var(--line)\"/>", x0, y, x1, y))
                    .append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%d\" x2=\"%.1f\" y2=\"%d\" stroke=\"var(--line)\"/>", x, y0, x, y1))
                    .append(String.format(Locale.ROOT, "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\">%d%%</text>", x0 - 6, y + 4, t))
                    .append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%d%%</text>", x, y1 + 16, t));
        }
        s.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"var(--muted)\" stroke-dasharray=\"5 4\"/>", x0, y1, x1, y0));
        s.append(String.format(Locale.ROOT, "<text x=\"%d\" y=\"%d\" text-anchor=\"middle\">Forecast probability</text>", (x0 + x1) / 2, y1 + 34));
        s.append(String.format(Locale.ROOT, "<text transform=\"translate(12 %d) rotate(-90)\" text-anchor=\"middle\">How often it came true</text>", (y0 + y1) / 2));
        int maxN = a.bins().stream().mapToInt(Bin::n).max().orElse(1);
        StringBuilder path = new StringBuilder();
        for (Bin b : a.bins()) {
            if (b.n() == 0) continue;
            path.append(path.length() == 0 ? "M" : " L").append(String.format(Locale.ROOT, "%.1f %.1f",
                    x0 + size * b.avgForecast(), y1 - size * b.observed()));
        }
        s.append("<path d=\"").append(path).append("\" fill=\"none\" stroke=\"var(--accent)\" stroke-opacity=\".45\" stroke-width=\"1.5\"/>");
        for (Bin b : a.bins()) {
            if (b.n() == 0) continue;
            double px = x0 + size * b.avgForecast(), py = y1 - size * b.observed();
            double[] ci = wilsonInterval(b.observed(), b.n(), 1.645);
            double r = 4 + 9 * Math.sqrt(b.n() / (double) maxN);
            s.append(String.format(Locale.ROOT, "<line x1=\"%.1f\" y1=\"%.1f\" x2=\"%.1f\" y2=\"%.1f\" stroke=\"var(--accent)\" stroke-width=\"1.5\"/>",
                    px, y1 - size * ci[0], px, y1 - size * ci[1]))
                    .append(String.format(Locale.ROOT, "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"%.1f\" fill=\"%s\" stroke=\"var(--accent)\" stroke-width=\"1.5\">"
                            + "<title>Forecasts of %.0f-%.0f%%: %d predictions, average %.0f%%, came true %.0f%%</title></circle>",
                            px, py, r, b.n() >= 5 ? "var(--accent)" : "var(--card)", b.lo() * 100, b.hi() * 100, b.n(),
                            b.avgForecast() * 100, b.observed() * 100));
        }
        return s.append("</svg>").toString();
    }

    static String weeklySvg(Accuracy a) {
        List<WeekRow> w = a.weeks().stream().filter(r -> r.comparable() > 0).toList();
        if (w.size() < 2) return "<p class=\"muted\">Not enough weeks of comparable predictions yet to draw a trend.</p>";
        int x0 = 44, x1 = 460, y0 = 12, y1 = 232;
        double max = 0.25;
        for (WeekRow r : w) max = Math.max(max, Math.max(r.compBrier(), Math.max(r.compRaw(), r.compBase())));
        double ymax = Math.ceil(max / 0.05) * 0.05;
        java.util.function.IntToDoubleFunction X = i -> x0 + 10 + (x1 - x0 - 20) * (w.size() == 1 ? 0.5 : i / (double) (w.size() - 1));
        java.util.function.DoubleUnaryOperator Y = v -> y1 - (y1 - y0) * v / ymax;
        StringBuilder s = new StringBuilder("<svg viewBox=\"0 0 480 262\" role=\"img\" aria-label=\"Brier score by week\">");
        for (double t = 0; t <= ymax + 1e-9; t += 0.05)
            s.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"var(--line)\"/><text x=\"%d\" y=\"%.1f\" text-anchor=\"end\">%.2f</text>",
                    x0, Y.applyAsDouble(t), x1, Y.applyAsDouble(t), x0 - 6, Y.applyAsDouble(t) + 4, t));
        s.append(String.format(Locale.ROOT, "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"var(--muted)\" stroke-dasharray=\"2 3\"/>",
                x0, Y.applyAsDouble(0.25), x1, Y.applyAsDouble(0.25)));
        int every = Math.max(1, (int) Math.ceil(w.size() / 7.0));
        for (int i = 0; i < w.size(); i++)
            if (i % every == 0 || i == w.size() - 1)
                s.append(String.format(Locale.ROOT, "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\">%s</text>", X.applyAsDouble(i), y1 + 18,
                        w.get(i).week().format(DateTimeFormatter.ofPattern("d MMM", Locale.UK))));
        Object[][] series = {{(java.util.function.ToDoubleFunction<WeekRow>) WeekRow::compRaw, "var(--accent)", "stroke-dasharray=\"5 4\" stroke-opacity=\".55\"", 1.5},
                {(java.util.function.ToDoubleFunction<WeekRow>) WeekRow::compBase, "var(--muted)", "", 2.0},
                {(java.util.function.ToDoubleFunction<WeekRow>) WeekRow::compBrier, "var(--accent)", "", 2.5}};
        for (Object[] se : series) {
            @SuppressWarnings("unchecked")
            java.util.function.ToDoubleFunction<WeekRow> f = (java.util.function.ToDoubleFunction<WeekRow>) se[0];
            StringBuilder p = new StringBuilder();
            for (int i = 0; i < w.size(); i++)
                p.append(i == 0 ? "M" : " L").append(String.format(Locale.ROOT, "%.1f %.1f", X.applyAsDouble(i), Y.applyAsDouble(f.applyAsDouble(w.get(i)))));
            s.append("<path d=\"").append(p).append("\" fill=\"none\" stroke=\"").append(se[1]).append("\" stroke-width=\"")
                    .append(se[3]).append("\" ").append(se[2]).append("/>");
        }
        for (int i = 0; i < w.size(); i++) {
            WeekRow r = w.get(i);
            s.append(String.format(Locale.ROOT, "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"3.5\" fill=\"var(--accent)\"><title>Week of %s: Cassandra %.3f, base rate %.3f (%d predictions)</title></circle>",
                    X.applyAsDouble(i), Y.applyAsDouble(r.compBrier()), r.week().format(WEB_DAY), r.compBrier(), r.compBase(), r.comparable()));
        }
        return s.append("</svg>").toString();
    }

    // ------------------------------------------------------------------ self-test (--selftest)

    interface Check { void run() throws Exception; }

    static void expect(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void near(double got, double want, String what) {
        if (Double.isNaN(got) || Math.abs(got - want) > 1e-6)
            throw new AssertionError(what + ": expected " + want + ", got " + got);
    }

    /** A prediction for tests: term "t", graded on its due date unless pending. */
    static Pred testPred(String id, LocalDate made, int days, String kind, String outcome, double p, String features) {
        LocalDate due = made.plusDays(days);
        return new Pred(id, made, due, "t", "t", kind, "-", p, p, outcome,
                outcome.equals("PENDING") ? "-" : due.toString(), features);
    }

    static void deleteQuietly(Path p) {
        try (var s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        } catch (IOException ignored) { /* temporary files */ }
    }

    /**
     * Run Cassandra's built-in checks. Everything happens offline in temporary folders, so real data is never
     * touched. Returns the number of failed checks.
     */
    static int selfTest() {
        java.io.PrintStream out = System.out;
        LocalDate today0 = TODAY;
        Instant now0 = NOW;
        Map<String, Check> checks = new LinkedHashMap<>();
        Path tmp;
        try {
            tmp = Files.createTempDirectory("cassandra-selftest-");
        } catch (IOException e) {
            out.println("Could not create a temporary folder: " + e.getMessage());
            return 1;
        }
        LocalDate d0 = LocalDate.of(2026, 10, 1);

        checks.put("Brier score", () -> {
            List<Pred> ps = List.of(testPred("a", d0, 3, "TOP5", "TRUE", 0.8, ""),
                    testPred("b", d0, 3, "TOP5", "FALSE", 0.3, ""));
            near(brier(ps, Pred::p), (0.04 + 0.09) / 2, "mean of (0.8-1)^2 and (0.3-0)^2");
            near(brier(ps, p -> 0.5), 0.25, "a coin flip always scores 0.25");
        });

        checks.put("Base-rate forecaster only uses results known at the time", () -> {
            List<Pred> ps = new ArrayList<>();
            for (int i = 0; i < 12; i++)
                ps.add(testPred("p" + i, d0.plusDays(i), 3, "TOP5", i % 3 == 0 ? "FALSE" : "TRUE", 0.7, ""));
            Map<String, Double> base = baseRates(ps);
            expect(!base.containsKey("p5"), "made on day 5, only 3 earlier results are known: no base rate yet");
            // made on day 10: known are those graded by day 10, i.e. made on days 0-7 (8 results, 5 true)
            long hits = ps.subList(0, 8).stream().filter(p -> p.outcome().equals("TRUE")).count();
            near(base.get("p10"), (hits + 0.5) / 9.0, "base rate for the prediction made on day 10");
        });

        checks.put("Accuracy verdicts: beating, worse, too early", () -> {
            Random rnd = new Random(7);
            List<Pred> good = new ArrayList<>(), bad = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                String o = rnd.nextDouble() < 0.5 ? "TRUE" : "FALSE";
                good.add(testPred("g" + i, d0.plusDays(i), 3, "TOP5", o, o.equals("TRUE") ? 0.9 : 0.1, ""));
                bad.add(testPred("b" + i, d0.plusDays(i), 3, "TOP5", o, o.equals("TRUE") ? 0.1 : 0.9, ""));
            }
            expect(computeAccuracy(good, tmp).verdict() == Verdict.BEATING, "a well-informed forecaster beats the base rate");
            expect(computeAccuracy(bad, tmp).verdict() == Verdict.WORSE, "a backwards forecaster is worse");
            expect(computeAccuracy(good.subList(0, 20), tmp).verdict() == Verdict.TOO_EARLY, "20 results: too early");
            Accuracy a = computeAccuracy(good, tmp);
            expect(a.ci()[0] <= a.skill() && a.skill() <= a.ci()[1], "the skill score lies inside its interval");
        });

        checks.put("The interval allows for stories predicted on several days", () -> {
            // Six stories, each the only one predicted about for eight days running. Within a story every
            // prediction succeeds or fails together, so 48 days of predictions carry only six stories' worth
            // of evidence: resampling days alone would overstate how sure we can be.
            List<Pred> ps = new ArrayList<>();
            for (int s = 0; s < 6; s++)
                for (int i = 0; i < 8; i++) {
                    LocalDate made = d0.plusDays(s * 8 + i);
                    double p = s % 3 == 2 ? 0.2 : 0.8;   // right about four stories, wrong about two
                    String o = (s % 2 == 0) ? "TRUE" : "FALSE";
                    if (o.equals("FALSE")) p = 1 - p;
                    ps.add(new Pred("s" + s + "-" + i, made, made.plusDays(3), "story" + s, "story" + s, "TOP5", "-",
                            p, p, o, made.plusDays(3).toString(), ""));
                }
            Accuracy a = computeAccuracy(ps, tmp);
            expect(a.stories() == 6 && a.days() > 30, "days and stories are counted");
            double byDay = a.ciDay()[1] - a.ciDay()[0], byStory = a.ciStory()[1] - a.ciStory()[0];
            expect(byStory > 1.5 * byDay, "resampling by story gives the wider interval here");
            near(a.ci()[0], Math.min(a.ciDay()[0], a.ciStory()[0]), "the lower end is the lower of the two");
            near(a.ci()[1], Math.max(a.ciDay()[1], a.ciStory()[1]), "the upper end is the higher of the two");
            expect(a.verdict() != Verdict.BEATING, "six stories are not enough to call her a winner");
        });

        checks.put("Recalibration", () -> {
            near(calibrate(0.8, null), 0.8, "no results: unchanged");
            expect(Math.abs(calibrate(0.8, new Stat(2, 0, 0.8, 0)) - 0.8) < 0.25, "a short record moves it only a little");
            expect(calibrate(0.8, new Stat(40, 20, 0.8, 0)) < 0.8, "overconfident record pulls forecasts down");
            expect(calibrate(0.6, new Stat(40, 38, 0.6, 0)) > 0.6, "underconfident record pushes forecasts up");
        });

        checks.put("Trend fit", () -> {
            List<double[]> pts = new ArrayList<>();
            for (int x = -4; x <= 0; x++) pts.add(new double[]{x, 0.30 + 0.02 * x});
            Forecast fc = fit(pts);
            near(fc.slope(), 0.02, "slope of an exact line");
            near(fc.fittedToday(), 0.30, "fitted value today");
            near(fc.sd(), 0.02, "the spread never goes below its 2-point floor");
            expect(fit(pts.subList(3, 5)) == null, "two days of data: no trend");
        });

        checks.put("Trend starts on the day a story first appeared", () -> {
            TODAY = d0.plusDays(10);
            List<HistRow> h = new ArrayList<>();
            for (int i = 5; i >= 1; i--) h.add(new HistRow(TODAY.minusDays(i), "other", 1, 5, 10, 0));
            h.add(new HistRow(TODAY.minusDays(2), "t", 2, 3, 10, 0));
            h.add(new HistRow(TODAY.minusDays(1), "t", 2, 4, 10, 0));
            List<double[]> pts = trendPoints(h, "t", 0.5);
            expect(pts.size() == 3, "two earlier days plus today, not " + pts.size());
            near(pts.get(0)[0], -2, "first point is the day it appeared");
            expect(firstSeen(h, "t").equals(TODAY.minusDays(2)), "first seen two days ago");
        });

        checks.put("Momentum from daily history", () -> {
            TODAY = d0.plusDays(10);
            List<HistRow> h = new ArrayList<>();
            for (int i = 1; i <= 3; i++) h.add(new HistRow(TODAY.minusDays(i), "t", 1, 2, 10, 0));   // 20% share
            expect(momentumOf(h, "t", 0.30).label().equals("accelerating"), "20% -> 30% is accelerating");
            expect(momentumOf(h, "t", 0.21).label().equals("steady"), "20% -> 21% is steady");
            expect(momentumOf(h, "t", 0.10).label().equals("fading"), "20% -> 10% is fading");
            expect(momentumOf(h, "other", 0.30).label().equals("new"), "absent before: new");
            expect(momentumOf(List.of(), "t", 0.30).label().equals("unclear"), "no earlier runs: unclear");
            near(momentumOf(h, "t", 0.30).before(), 0.20, "average share before");
        });

        checks.put("Probabilities start from the base rate", () -> {
            TODAY = d0.plusDays(30);
            List<Pred> known = new ArrayList<>();
            for (int i = 0; i < 6; i++) known.add(testPred("r1-" + i, d0.plusDays(i), 3, "TOP5", "TRUE", 0.7, "r=1;m=steady"));
            for (int i = 0; i < 4; i++) known.add(testPred("r2-" + i, d0.plusDays(i), 3, "TOP5", "FALSE", 0.7, "r=2;m=steady"));
            double w = MIN_FOR_CALIBRATION, guess = 0.5;
            double start = (6 + w * guess) / (10 + w);   // her guess counts as w results alongside the record
            near(fromBaseRate(known, "TOP5@3", guess)[1], (6 + 0.5) / 11.0, "the type's base rate is reported");
            near(fromBaseRate(known, "TOP5@3", guess)[0], start, "no evidence: base rate blended with her guess");
            near(fromBaseRate(known, "TOP5@3", guess, "r=1")[4], (6 + BASE_PRIOR_WEIGHT * start) / (6 + BASE_PRIOR_WEIGHT),
                    "the evidence: rank 1 pulled towards its own record");
            near(fromBaseRate(known, "TOP5@3", guess, "r=1")[0], start, "evidence with no record of its own: no say");
            near(fromBaseRate(known, "TOP5@3", guess, "r=3")[4], start, "no rank-3 results: stays at the start");
            expect(fromBaseRate(known, "TOP5@3", guess, "r=3")[2] == 10, "results counted for the whole type");
            double gap10 = fromBaseRate(known, "TOP5@3", 0.9)[0] - fromBaseRate(known, "TOP5@3", 0.1)[0];
            List<Pred> more = new ArrayList<>(known);
            for (int i = 0; i < 30; i++) more.add(testPred("m-" + i, d0.plusDays(i % 20), 3, "TOP5", "TRUE", 0.7, ""));
            double gap40 = fromBaseRate(more, "TOP5@3", 0.9)[0] - fromBaseRate(more, "TOP5@3", 0.1)[0];
            expect(gap40 < gap10 / 2, "her guess counts for less as the record grows");
            expect(fromBaseRate(List.of(), "TOP5@3", guess) == null, "no results: use the first guess");
            TODAY = d0.plusDays(4);   // only 4 results are graded by now; later ones must not count
            double[] early = fromBaseRate(known, "TOP5@3", guess);
            expect(early[2] == 4, "4 results known by day 4, not " + early[2]);
            near(early[0], (2 + w * guess) / (4 + w), "results not yet known are ignored");
            TODAY = d0.plusDays(2);
            expect(fromBaseRate(known, "TOP5@3", guess) == null, "nothing graded yet: use the first guess");
        });

        checks.put("Evidence earns its say", () -> {
            TODAY = d0.plusDays(40);
            List<Pred> helps = new ArrayList<>(), hurts = new ArrayList<>();
            for (int i = 0; i < 30; i++) {   // the start says 50%; the evidence says 80% or 20%
                boolean up = i % 2 == 0;
                String f = "q=0.5000;e=" + (up ? "0.8000" : "0.2000") + ";x=" + EVIDENCE_RULES;
                helps.add(testPred("h-" + i, d0.plusDays(i), 3, "TOP5", up ? "TRUE" : "FALSE", 0.5, f));
                hurts.add(testPred("x-" + i, d0.plusDays(i), 3, "TOP5", up ? "FALSE" : "TRUE", 0.5, f));
            }
            double wh = evidenceWeight(helps, "TOP5@3");
            near(wh, 30.0 / (30 + EVIDENCE_PRIOR), "evidence that is always right earns its full say, shrunk by its count");
            near(evidenceWeight(hurts, "TOP5@3"), 0, "evidence that points the wrong way gets no say");
            near(evidenceWeight(List.of(), "TOP5@3"), 0, "no record: no say");
            List<Pred> older = new ArrayList<>();   // predictions without q= and e= (before 2.3) don't count
            for (int i = 0; i < 10; i++) older.add(testPred("o-" + i, d0.plusDays(i), 3, "TOP5", "TRUE", 0.5, "r=1"));
            near(evidenceWeight(older, "TOP5@3"), 0, "predictions from before 2.3 are ignored");
            List<Pred> otherEdition = new ArrayList<>();   // the say earned by different evidence doesn't carry over
            for (Pred p : helps) otherEdition.add(testPred(p.id(), p.made(), 3, "TOP5", p.outcome(), 0.5,
                    p.features().replace(";x=" + EVIDENCE_RULES, ";x=1")));
            near(evidenceWeight(otherEdition, "TOP5@3"), 0, "weight earned under other evidence rules is ignored");
        });

        checks.put("Perennial topics: detected, and limited to their slots", () -> {
            TODAY = d0.plusDays(20);
            List<HistRow> h = new ArrayList<>();
            for (int i = 1; i <= 10; i++) {   // "ai" in the top 10 on all 10 runs, "storm" on 3 of them
                h.add(new HistRow(TODAY.minusDays(i), "ai", 1, 9, 50, 0));
                if (i <= 3) h.add(new HistRow(TODAY.minusDays(i), "storm", 2, 5, 50, 0));
            }
            expect(isTopic(h, "ai") && !isTopic(h, "storm"), "ai is a topic; storm is a story");
            expect(!isTopic(h.subList(0, 6), "ai"), "too few runs to judge: nothing is a topic");
            List<Article> as = new ArrayList<>();
            for (int i = 0; i < 6; i++) as.add(new Article("s" + i, "AI rules " + i, "", NOW, ""));
            for (int i = 0; i < 4; i++) as.add(new Article("s" + i, "Storm floods " + i, "", NOW, ""));
            for (int i = 0; i < 3; i++) as.add(new Article("s" + i, "Binance hack " + i, "", NOW, ""));
            Snapshot snap = snapshotOf(as, 3);
            int saved = PREDICTED_STORIES, slots = TOPIC_SLOTS;
            try {
                PREDICTED_STORIES = 2;
                TOPIC_SLOTS = 1;
                List<Story> one = chooseStories(snap.reps, snap, h);
                expect(one.size() == 2 && one.get(0).term().equals("ai") && one.get(0).topic(), "the topic keeps its slot");
                TOPIC_SLOTS = 0;
                List<Story> none = chooseStories(snap.reps, snap, h);
                expect(none.stream().noneMatch(Story::topic) && none.get(0).rank() == 2,
                        "no topic slots: news stories from rank 2 down, got " + none);
            } finally {
                PREDICTED_STORIES = saved;
                TOPIC_SLOTS = slots;
            }
        });

        checks.put("Reader call-outs ignored from story rules 3; older predictions keep their rules", () -> {
            List<Article> as = new ArrayList<>();
            for (int i = 0; i < 3; i++) as.add(new Article("s" + i,
                    "Share your experience trying to find flatmates " + i, "", NOW, ""));
            for (int i = 0; i < 3; i++) as.add(new Article("s" + i, "Binance hack " + i, "", NOW, ""));
            expect(snapshotOf(as, 3).reps.size() == 1, "call-out wording is not a story under rules 3: "
                    + snapshotOf(as, 3).reps);
            expect(snapshotOf(as, 2).reps.size() == 2, "but still was under rules 2, for grading: " + snapshotOf(as, 2).reps);
            expect(snapshotOf(as, 3).total == 3, "call-outs don't count towards the day's headlines");
        });

        checks.put("A fading story is a miss for TONE_HOLDS, a void for TONE_PERSIST", () -> {
            TODAY = d0.plusDays(3);
            Snapshot empty = new Snapshot(new HashMap<>(), List.of(), 100);
            Pred holds = testPred("t1", d0, 3, "TONE_HOLDS", "PENDING", 0.7, "");
            Pred persist = testPred("t2", d0, 3, "TONE_PERSIST", "PENDING", 0.7, "");
            expect(resolve(holds.with("PENDING", "-"), empty).outcome().equals("FALSE"), "TONE_HOLDS: faded = miss");
            expect(resolve(persist.with("PENDING", "-"), empty).outcome().equals("VOID"), "TONE_PERSIST: faded = void");
        });

        checks.put("First guesses learn only from guesses made under the current rules", () -> {
            TODAY = d0.plusDays(30);
            List<Pred> known = new ArrayList<>();
            // old-rules guesses of 50% on claims that came true 1 time in 4: they say nothing about the new rules
            for (int i = 0; i < 20; i++)
                known.add(testPred("o-" + i, d0.plusDays(i), 3, "SHARE_UP", i % 4 == 0 ? "TRUE" : "FALSE", 0.5, "t=up"));
            expect(guessRecord(known, "SHARE_UP@3") == null, "guesses without g=" + GUESS_RULES + " are ignored");
            for (int i = 0; i < 20; i++)
                known.add(testPred("n-" + i, d0.plusDays(i), 3, "SHARE_UP", i % 4 == 0 ? "TRUE" : "FALSE", 0.5,
                        "t=up;g=" + GUESS_RULES));
            Stat s = guessRecord(known, "SHARE_UP@3");
            expect(s != null && s.n() == 20, "the 20 current-rules guesses are used");
            expect(calibrate(0.5, s) < 0.45, "guesses that ran high are pulled down");
        });

        checks.put("Grading predictions when they fall due", () -> {
            TODAY = d0.plusDays(10);
            List<Doc> docs = new ArrayList<>();
            for (int i = 0; i < 4; i++)
                docs.add(analyse(new Article("x", "Port strike crisis deepens " + i, "Attack and fear as talks collapse",
                        NOW, "")));
            Map<String, List<Doc>> index = new HashMap<>();
            index.put("port", docs);
            Snapshot snap = new Snapshot(index, List.of("port"), 8);
            Pred top = new Pred("1", TODAY.minusDays(3), TODAY, "port", "port", "TOP5", "-", .7, .7, "PENDING", "-", "");
            Pred gone = new Pred("2", TODAY.minusDays(3), TODAY, "gone", "gone", "TOP5", "-", .7, .7, "PENDING", "-", "");
            Pred future = new Pred("3", TODAY, TODAY.plusDays(3), "port", "port", "TOP5", "-", .7, .7, "PENDING", "-", "");
            Pred late = new Pred("4", TODAY.minusDays(9), TODAY.minusDays(GRACE_DAYS + 1), "port", "port", "TOP5", "-",
                    .7, .7, "PENDING", "-", "");
            Pred up = new Pred("5", TODAY.minusDays(3), TODAY, "port", "port", "SHARE_UP", "0.1000", .5, .5, "PENDING", "-", "");
            Pred tone = new Pred("6", TODAY.minusDays(3), TODAY, "port", "port", "TONE_PERSIST", "NEG", .7, .7, "PENDING", "-", "");
            expect(resolve(top, snap).outcome().equals("TRUE"), "still in the top 5: came true");
            expect(resolve(gone, snap).outcome().equals("FALSE"), "out of the top 5: didn't happen");
            expect(resolve(future, snap) == future, "not yet due: unchanged");
            expect(resolve(late, snap).outcome().equals("VOID"), "past the grace period: void");
            expect(resolve(up, snap).outcome().equals("TRUE"), "share 50% is above 10%");
            expect(resolve(tone, snap).outcome().equals("TRUE"), "coverage still negative");
        });

        checks.put("Saving and loading predictions, old and new formats", () -> {
            Path d = Files.createDirectories(tmp.resolve("persist"));
            List<Pred> ps = new ArrayList<>(List.of(testPred("x1", d0, 3, "TOP5", "TRUE", 0.75, "r=1;m=new;b=0.8000"),
                    testPred("x2", d0, 7, "TOP5", "PENDING", 0.6, "")));
            TODAY = d0;
            saveState(d, new ArrayList<>(), ps, List.of(), null, "t");
            List<Pred> back = loadPreds(d);
            expect(back.equals(ps), "predictions read back exactly as saved");
            expect("0.8000".equals(back.get(0).feature("b")), "evidence column kept");
            Files.write(d.resolve("predictions.tsv"), List.of(String.join("\t", "old", "2026-10-01", "2026-10-04", "t", "t",
                    "TOP5", "-", "0.7000", "0.7000", "TRUE", "2026-10-04")), StandardCharsets.UTF_8);
            List<Pred> old = loadPreds(d);
            expect(old.size() == 1 && old.get(0).features().isEmpty(), "an 11-column line from an older file loads");
        });

        checks.put("Settings file", () -> {
            Path d = Files.createDirectories(tmp.resolve("settings"));
            expect(loadSettings(d).equals(Settings.defaults()), "no file: the defaults");
            Settings s = new Settings(List.of("https://example.org/a.xml", "https://example.org/b.xml"), 12, 2, 0.05, 21, 7, 3, 2);
            saveSettings(d, s);
            expect(loadSettings(d).equals(s), "settings read back exactly as saved");
            Files.writeString(d.resolve(CONFIG), "predicted.stories=9\ngrace.days=soon\n");
            Settings bad = loadSettings(d);
            expect(bad.predictedStories() == 3 && bad.graceDays() == 2, "out-of-range and garbled values fall back");
        });

        checks.put("Run lock stops a second run saving at the same time", () -> {
            Path d = tmp.resolve("lock");
            boolean blocked = withLock(d, () -> {
                try {
                    withLock(d, () -> null);
                    return false;
                } catch (BusyException e) {
                    return true;
                }
            });
            expect(blocked, "a second run is refused while the first holds the lock");
            expect(withLock(d, () -> "free").equals("free"), "the lock is released afterwards");
        });

        checks.put("Reading an RSS feed", () -> {
            String rss = "<?xml version=\"1.0\"?><rss version=\"2.0\"><channel>"
                    + "<item><title>&lt;b&gt;Bridge&lt;/b&gt; closure causes delays</title>"
                    + "<description><![CDATA[<p>Traffic chaos.</p> Continue reading...]]></description>"
                    + "<link> https://example.org/1 </link><pubDate>Sun, 25 Oct 2026 09:00:00 GMT</pubDate></item>"
                    + "<item><title>No date here</title><description>x</description></item>"
                    + "<item><title>  </title><description>blank titles are skipped</description></item>"
                    + "</channel></rss>";
            List<Article> a = parseFeed(rss.getBytes(StandardCharsets.UTF_8), "example.org");
            expect(a.size() == 2, "two usable items, not " + a.size());
            expect(a.get(0).title().equals("Bridge closure causes delays"), "HTML removed from the title");
            expect(a.get(0).body().equals("Traffic chaos."), "boilerplate removed: '" + a.get(0).body() + "'");
            expect(a.get(0).link().equals("https://example.org/1"), "link kept and trimmed");
            expect(a.get(0).published().equals(Instant.parse("2026-10-25T09:00:00Z")), "publication time read");
            expect(a.get(1).published().equals(NOW), "missing date: treated as now");
            String evil = "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                    + "<rss><channel><item><title>&x;</title></item></channel></rss>";
            boolean refused;
            try { parseFeed(evil.getBytes(StandardCharsets.UTF_8), "x"); refused = false; }
            catch (Exception e) { refused = true; }
            expect(refused, "a feed with a DOCTYPE (XXE attack) is refused");
        });

        checks.put("Story words: promotions, amounts, contractions", () -> {
            List<String> t = tokenize("Binance denies $6.3bn hack. Don’t get Pushing Buttons delivered to your "
                    + "inbox? Sign up here. Get our breaking news email, free app or daily news podcast. "
                    + "Ministers won’t act, sign up for the Politics newsletter here");
            expect(t.contains("binance") && t.contains("hack"), "real words kept: " + t);
            expect(!t.contains("bn") && !t.contains("sign") && !t.contains("up"), "no 'bn', 'sign' or 'up': " + t);
            expect(!t.contains("pushing") && !t.contains("podcast") && !t.contains("newsletter"), "promotions gone: " + t);
            expect(!t.contains("won"), "\"won't\" is not the positive word \"won\": " + t);
            expect(tokenize("Sign up here", true).contains("sign"), "the 2.1 rules are unchanged for old predictions");
        });

        checks.put("Generic words can't be stories; old predictions graded by old rules", () -> {
            List<Article> as = new ArrayList<>();
            for (int i = 0; i < 4; i++) as.add(new Article("s" + i, "Government spokesperson speaks " + i,
                    "Sign up here for more", NOW, ""));
            for (int i = 0; i < 3; i++) as.add(new Article("s" + i, "Binance hack inquiry " + i, "", NOW, ""));
            Snapshot now = snapshotOf(as, false), old = snapshotOf(as, true);
            expect(!now.reps.contains("government") && !now.reps.contains("up"), "no generic stories: " + now.reps);
            expect(now.reps.contains("binance") || now.reps.contains("hack"), "the real story leads: " + now.reps);
            expect(old.inTop5("up") && !now.inTop5("up"), "'up' was a story under 2.1 rules only");
        });

        checks.put("Duplicate headlines removed; text wrapping; CSV quoting", () -> {
            List<Article> a = dedupe(List.of(new Article("a", "Same Story", "", NOW, ""),
                    new Article("b", "same story", "", NOW, ""), new Article("c", "Other", "", NOW, "")));
            expect(a.size() == 2, "duplicate (ignoring case) removed");
            String w = wrap("word ".repeat(80).trim(), "  ");
            for (String line : w.split("\n")) expect(line.length() <= WRAP, "wrapped line too long: " + line.length());
            expect(csv("a,b").equals("\"a,b\""), "comma quoted");
            expect(csv("say \"hi\"").equals("\"say \"\"hi\"\"\""), "quotes doubled");
            expect(csv("plain").equals("plain"), "plain text untouched");
        });

        checks.put("Headline archive round trip", () -> {
            Path d = tmp.resolve("archive");
            TODAY = d0;
            NOW = Instant.parse("2026-10-01T08:15:00Z");
            List<Article> a = List.of(new Article("bbc", "Title one", "Body one", Instant.parse("2026-10-01T07:00:00Z"),
                    "https://example.org/1"), new Article("guardian", "Title two", "", NOW, ""));
            saveArchive(d, a);
            ArchiveDay back = loadArchiveDay(archiveFiles(d).get(0));
            expect(back.date().equals(d0) && back.ran().equals(NOW), "date and run time kept");
            expect(back.articles().equals(a), "headlines read back exactly");
        });

        checks.put("End to end: six demo days, grading, and exact replay", () -> {
            Path a = tmp.resolve("demo"), b = tmp.resolve("demo-replay");
            for (int i = 0; i < 6; i++) {
                TODAY = d0.plusDays(i);
                NOW = TODAY.atTime(12, 0).toInstant(ZoneOffset.UTC);
                FORMS.clear();
                forecastRun(dedupe(demoArticles()), a, true);
            }
            for (String f : List.of("history.tsv", "predictions.tsv", LATEST))
                expect(Files.exists(a.resolve(f)), f + " written");
            expect(archiveFiles(a).size() == 6, "six days archived");
            List<Pred> ps = loadPreds(a);
            expect(ps.stream().anyMatch(Pred::graded), "predictions graded by day 6");
            expect(ps.stream().allMatch(p -> p.feature("m") != null || p.feature("s") != null),
                    "every prediction records its evidence");
            expect(loadLatest(a) != null, "latest-run snapshot readable");
            replay(a, b, Settings.defaults(), line -> { }, () -> false);
            expect(Files.readString(a.resolve("history.tsv")).equals(Files.readString(b.resolve("history.tsv"))),
                    "replay reproduces history.tsv exactly");
            expect(Files.readString(a.resolve("predictions.tsv")).equals(Files.readString(b.resolve("predictions.tsv"))),
                    "replay reproduces predictions.tsv exactly");
            expect(holdsTrackRecord(b), "replay folder holds a track record");
        });

        checks.put("Publishing a website", () -> {
            Path a = tmp.resolve("demo"), site = tmp.resolve("site");
            publish(a, site, false, "https://example.org/");
            for (String f : List.of("index.html", "feed.xml", "predictions.csv", "predictions.sha256", SINCE))
                expect(Files.exists(site.resolve(f)), f + " written");
            String recorded = Files.readString(site.resolve("predictions.sha256")).split(" ")[0];
            expect(recorded.equals(sha256(site.resolve("predictions.csv"))), "fingerprint matches the CSV");
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document rss = f.newDocumentBuilder().parse(site.resolve("feed.xml").toFile());
            expect(rss.getElementsByTagName("item").getLength() > 0, "RSS feed parses and has items");
            expect(Files.readString(site.resolve("index.html")).contains("Demo data"),
                    "demo data labelled even without --demo");
            List<String> csvLines = Files.readAllLines(site.resolve("predictions.csv"));
            expect(csvLines.size() == loadPreds(a).size() + 1, "CSV has every prediction plus a header");
        });

        // ---- run them
        String bar = "=".repeat(WRAP);
        out.println(bar);
        out.println(" CASSANDRA - self-test (offline, in " + tmp + ")");
        out.println(bar);
        int failed = 0;
        java.io.PrintStream quiet = new java.io.PrintStream(java.io.OutputStream.nullOutputStream());
        long t0 = System.currentTimeMillis();
        for (var c : checks.entrySet()) {
            Settings.defaults().apply();   // checks never depend on a local cassandra.properties
            System.setOut(quiet);
            String error = null;
            try {
                c.getValue().run();
            } catch (Throwable e) {
                error = e instanceof AssertionError ? e.getMessage() : e.toString();
            } finally {
                System.setOut(out);
                TODAY = today0;
                NOW = now0;
                FORMS.clear();
            }
            if (error == null) out.println("  PASS  " + c.getKey());
            else {
                failed++;
                out.println("  FAIL  " + c.getKey());
                out.println(wrap(error, "          "));
            }
        }
        deleteQuietly(tmp);
        out.println();
        out.println(failed == 0
                ? String.format(Locale.ROOT, "All %d checks passed in %.1f seconds.", checks.size(),
                (System.currentTimeMillis() - t0) / 1000.0)
                : failed + " of " + checks.size() + " checks FAILED.");
        out.println("(The desktop window is not covered: it needs a screen. Live feeds are not fetched.)");
        return failed;
    }

    // ------------------------------------------------------------------ run lock

    static final String LOCK = "cassandra.lock";

    /** Raised when another run (scheduled, or from the window) is saving to the same folder. */
    @SuppressWarnings("serial")
    static final class BusyException extends IOException {
        BusyException() {
            super("Another Cassandra run is saving to this data folder right now, so this run stopped without "
                    + "saving. Try again in a moment.");
        }
    }

    interface IOWork<T> { T run() throws IOException; }

    /** Run work while holding the data folder's lock (an OS file lock on cassandra.lock). */
    static <T> T withLock(Path dir, IOWork<T> work) throws IOException {
        Files.createDirectories(dir);
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(dir.resolve(LOCK),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = ch.tryLock()) {
            if (lock == null) throw new BusyException();
            return work.run();
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new BusyException();   // held by another run in this same program
        }
    }

    // ------------------------------------------------------------------ latest-run snapshot (read by the GUI)

    static final String LATEST = "latest-run.tsv";

    record SnapArticle(String source, String title, String link, Instant published) {}

    /** One of the leading stories as the latest run saw it. fc is null when there was no trend to fit. */
    record SnapStory(int rank, String term, String label, int articles, double share, double net, Tone tone,
                     String momentum, LocalDate firstSeen, int points, boolean isNew, Forecast fc,
                     List<SnapArticle> headlines, boolean topic) {}

    /** What the latest saved run found, so the GUI can show it without fetching or recomputing anything. */
    record Latest(LocalDate date, Instant ranAt, int headlines, Domain domain, long sources, List<String> related,
                  List<SnapStory> stories, List<String> predictionIds, Scenario scenario, List<Other> others) {}

    static String cell(String s) { return s == null ? "" : s.replaceAll("[\\t\\r\\n]+", " ").trim(); }

    /**
     * Save what this run found to latest-run.tsv, one tagged line per item (run, story, headline,
     * prediction, step, alternative, other). It is replaced on every run and nothing else reads it.
     */
    static void saveLatest(Path dir, RunResult r) throws IOException {
        List<String> out = new ArrayList<>();
        out.add(String.join("\t", "run", r.date().toString(), NOW.toString(), String.valueOf(r.headlines()),
                r.domain().name(), String.valueOf(r.sources()), String.join(",", r.related()),
                cell(r.scenario().confidence())));
        for (Story s : r.top()) {
            Forecast f = s.fc();
            out.add(String.join("\t", "story", String.valueOf(s.rank()), s.term(), cell(s.label()),
                    String.valueOf(s.docs().size()), Double.toString(s.share()), Double.toString(s.net()),
                    s.tone().name(), s.momentum(), s.firstSeen() == null ? "-" : s.firstSeen().toString(),
                    String.valueOf(s.points()), String.valueOf(r.anyPriorRuns() && s.firstSeen() == null),
                    f == null ? "-" : f.n() + "," + f.slope() + "," + f.fittedToday() + "," + f.sd() + ","
                            + f.xbar() + "," + f.sxx(), String.valueOf(s.topic())));
            s.docs().stream().sorted(Comparator.comparing((Doc d) -> d.article().published()).reversed()).limit(5)
                    .forEach(d -> out.add(String.join("\t", "headline", String.valueOf(s.rank()),
                            cell(d.article().source()), cell(d.article().title()), cell(d.article().link()),
                            d.article().published().toString())));
        }
        for (Pred p : r.fresh()) out.add("prediction\t" + p.id());
        for (String step : r.scenario().steps()) out.add("step\t" + cell(step));
        out.add("alternative\t" + cell(r.scenario().alternative()));
        for (Other o : r.others()) out.add("other\t" + cell(o.label()) + "\t" + o.articles());
        writeAtomically(dir.resolve(LATEST), out);
    }

    /** Read latest-run.tsv, or return null if there is none or it cannot be read. */
    static Latest loadLatest(Path dir) {
        Path f = dir.resolve(LATEST);
        if (!Files.exists(f)) return null;
        try {
            String[] run = null;
            List<SnapStory> stories = new ArrayList<>();
            Map<Integer, List<SnapArticle>> heads = new HashMap<>();
            List<String> ids = new ArrayList<>(), steps = new ArrayList<>();
            List<Other> others = new ArrayList<>();
            String alternative = "";
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String[] c = line.split("\t", -1);
                switch (c[0]) {
                    case "run" -> run = c;
                    case "story" -> {
                        int rank = Integer.parseInt(c[1]);
                        Forecast fc = null;
                        if (!c[12].equals("-")) {
                            String[] v = c[12].split(",");
                            fc = new Forecast(Integer.parseInt(v[0]), Double.parseDouble(v[1]), Double.parseDouble(v[2]),
                                    Double.parseDouble(v[3]), Double.parseDouble(v[4]), Double.parseDouble(v[5]));
                        }
                        stories.add(new SnapStory(rank, c[2], c[3], Integer.parseInt(c[4]), Double.parseDouble(c[5]),
                                Double.parseDouble(c[6]), Tone.valueOf(c[7]), c[8],
                                c[9].equals("-") ? null : LocalDate.parse(c[9]), Integer.parseInt(c[10]),
                                Boolean.parseBoolean(c[11]), fc, heads.computeIfAbsent(rank, k -> new ArrayList<>()),
                                c.length > 13 && Boolean.parseBoolean(c[13])));   // column added in 2.4
                    }
                    case "headline" -> heads.computeIfAbsent(Integer.parseInt(c[1]), k -> new ArrayList<>())
                            .add(new SnapArticle(c[2], c[3], c[4], Instant.parse(c[5])));
                    case "prediction" -> ids.add(c[1]);
                    case "step" -> steps.add(c[1]);
                    case "alternative" -> alternative = c[1];
                    case "other" -> others.add(new Other(c[1], Integer.parseInt(c[2])));
                    default -> { /* ignore lines from newer versions */ }
                }
            }
            if (run == null || stories.isEmpty()) return null;
            return new Latest(LocalDate.parse(run[1]), Instant.parse(run[2]), Integer.parseInt(run[3]),
                    Domain.valueOf(run[4]), Long.parseLong(run[5]),
                    run[6].isEmpty() ? List.of() : List.of(run[6].split(",")), stories, ids,
                    new Scenario(steps, alternative, run[7]), others);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ persistence

    static List<HistRow> loadHistory(Path dir) {
        List<HistRow> out = new ArrayList<>();
        Path f = dir.resolve("history.tsv");
        if (!Files.exists(f)) return out;
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String[] c = line.split("\t", -1);
                if (c.length < 6) continue;
                try {
                    out.add(new HistRow(LocalDate.parse(c[0]), c[1], Integer.parseInt(c[2]),
                            Integer.parseInt(c[3]), Integer.parseInt(c[4]), Double.parseDouble(c[5])));
                } catch (RuntimeException ignored) { /* skip malformed line */ }
            }
        } catch (IOException e) {
            System.out.println("Could not read " + f + ": " + e.getMessage());
        }
        return out;
    }

    static List<Pred> loadPreds(Path dir) {
        List<Pred> out = new ArrayList<>();
        Path f = dir.resolve("predictions.tsv");
        if (!Files.exists(f)) return out;
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String[] c = line.split("\t", -1);
                if (c.length < 11) continue;
                try {
                    out.add(new Pred(c[0], LocalDate.parse(c[1]), LocalDate.parse(c[2]), c[3], c[4], c[5], c[6],
                            Double.parseDouble(c[7]), Double.parseDouble(c[8]), c[9], c[10],
                            c.length > 11 ? c[11] : ""));   // older files have no evidence column
                } catch (RuntimeException ignored) { /* skip malformed line */ }
            }
        } catch (IOException e) {
            System.out.println("Could not read " + f + ": " + e.getMessage());
        }
        return out;
    }

    static void saveState(Path dir, List<HistRow> history, List<Pred> preds, List<String> reps,
                          Snapshot snap, String topTerm) throws IOException {
        Files.createDirectories(dir);

        // replace today's rows (so re-running on the same day does not duplicate them)
        history.removeIf(r -> r.date().equals(TODAY));
        for (int i = 0; i < reps.size(); i++) {
            String t = reps.get(i);
            List<Doc> ds = snap.index.get(t);
            double net = ds.stream().mapToInt(Cassandra::netSentiment).average().orElse(0);
            history.add(new HistRow(TODAY, t, i + 1, ds.size(), snap.total, net));
        }
        history.sort(Comparator.comparing(HistRow::date).thenComparingInt(HistRow::rank));
        List<String> h = new ArrayList<>();
        for (HistRow r : history)
            h.add(String.join("\t", r.date().toString(), r.term(), String.valueOf(r.rank()),
                    String.valueOf(r.count()), String.valueOf(r.total()),
                    String.format(Locale.ROOT, "%.4f", r.net())));
        writeAtomically(dir.resolve("history.tsv"), h);

        List<String> p = new ArrayList<>();
        for (Pred x : preds)
            p.add(String.join("\t", x.id(), x.made().toString(), x.due().toString(), x.term(), x.label(), x.kind(),
                    x.param(), String.format(Locale.ROOT, "%.4f", x.pRaw()),
                    String.format(Locale.ROOT, "%.4f", x.p()), x.outcome(), x.resolved(), x.features()));
        writeAtomically(dir.resolve("predictions.tsv"), p);
    }

    /**
     * Write to a temporary file beside the target, then rename it into place. Anything reading the file
     * (such as the GUI, while a scheduled run is saving) sees either the old version or the new one,
     * never a half-written file.
     */
    static void writeAtomically(Path target, List<String> lines) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, lines, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ------------------------------------------------------------------ maths

    static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }

    static double logit(double p) { return Math.log(p / (1 - p)); }

    static double sigmoid(double x) { return 1 / (1 + Math.exp(-x)); }

    static double phi(double z) { return 0.5 * (1 + erf(z / Math.sqrt(2))); }

    /** Abramowitz and Stegun 7.1.26, max error about 1.5e-7. */
    static double erf(double x) {
        double t = 1 / (1 + 0.3275911 * Math.abs(x));
        double y = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t
                + 0.254829592) * t * Math.exp(-x * x);
        return x >= 0 ? y : -y;
    }

    static String pct(double p) { return String.format(Locale.ROOT, "%.0f%%", p * 100); }

    // ------------------------------------------------------------------ narrative templates

    static String momentumSentence(String m) {
        return switch (m) {
            case "accelerating" -> "Because coverage is accelerating, developments are likely to arrive faster than usual.";
            case "fading" -> "Because coverage is fading, the story may slip from the headlines unless a new development revives it.";
            case "steady" -> "Coverage is steady, so expect a gradual rather than abrupt progression.";
            case "new" -> "As a new story, it may grow quickly over the next few days or vanish just as fast.";
            default -> "There is not yet enough daily history to say whether the pace will quicken or slow.";
        };
    }

    /** How a prediction's probability was arrived at, for the report. */
    static String startingPoint(Pred p) {
        String b = p.feature("b");
        if (p.feature("w") != null) return " [" + explainEvidence(p) + "]";
        if (b != null && p.feature("n") != null)
            return " [base rate " + pct(Double.parseDouble(b)) + " over " + p.feature("n") + (p.feature("n").equals("1") ? " result" : " results") + " and first guess "
                    + pct(p.pRaw()) + ", adjusted for the evidence]";
        if (b != null)
            return " [from the base rate of " + pct(Double.parseDouble(b)) + "; first guess " + pct(p.pRaw()) + "]";
        return Math.abs(p.p() - p.pRaw()) > 1e-9 ? " [recalibrated from " + pct(p.pRaw()) + "]" : "";
    }

    /** Was this story in the top 5 when the prediction was made? (Since 2.4 a story ranked 6-10 can get one.) */
    static boolean inTopFive(Pred p) {
        String r = p.feature("r");
        return r == null || Integer.parseInt(r) <= 5;
    }

    /**
     * Comparable predictions split by whether their story was a perennial topic or a news story (the p= evidence,
     * recorded since 2.4). Topic claims are often near-certain ("ai" stays in the top 5), so a good total can
     * hide a poor showing on news; this keeps them apart.
     */
    static void printTopics(Accuracy a) {
        Map<String, Double> base = baseRates(a.graded());
        Map<String, List<Pred>> by = new TreeMap<>();
        for (Pred p : a.comparable())
            if (p.feature("p") != null)
                by.computeIfAbsent((p.feature("p").equals("topic") ? "topic  " : "story  ") + p.key(),
                        k -> new ArrayList<>()).add(p);
        if (by.isEmpty()) return;
        System.out.println("\nTOPICS AND NEWS STORIES (comparable predictions made since 2.4)");
        System.out.println("  kind   type             count  came true  avg forecast  Brier  skill vs base rate");
        for (var e : by.entrySet()) {
            List<Pred> ps = e.getValue();
            double c = brier(ps, Pred::p), b = brier(ps, p -> base.get(p.id()));
            long t = ps.stream().filter(p -> p.outcome().equals("TRUE")).count();
            System.out.println(String.format(Locale.ROOT, "  %-22s %6d  %8.0f%%  %11.0f%%  %5.3f  %s", e.getKey(),
                    ps.size(), 100.0 * t / ps.size(), 100 * ps.stream().mapToDouble(Pred::p).average().orElse(0), c,
                    b == 0 ? "n/a" : String.format(Locale.ROOT, "%+.2f", 1 - c / b)));
        }
        System.out.println(wrap("A topic is a subject in the news almost every day (\"ai\", \"trump\"); a story is "
                + "everything else. Claims about topics are often near-certain, so the story rows show best whether "
                + "she can read the news.", "  "));
    }

    /** Where a 2.3 probability came from, in words: the start, what the evidence said, and its say. */
    static String explainEvidence(Pred p) {
        String n = p.feature("n");
        String start = "base rate " + pct(Double.parseDouble(p.feature("b"))) + " over " + n
                + (n.equals("1") ? " result" : " results") + " and first guess " + pct(p.pRaw()) + " give "
                + pct(Double.parseDouble(p.feature("q")));
        double w = Double.parseDouble(p.feature("w"));
        return start + (w < 0.005 ? "; the evidence (" + pct(Double.parseDouble(p.feature("e")))
                + ") has not yet earned a say"
                : "; the evidence says " + pct(Double.parseDouble(p.feature("e"))) + " and has earned "
                + pct(w) + " of a say");
    }

    /**
     * For each prediction type, whether its evidence has helped: the Brier score of where she started (q=)
     * against where the evidence took her (e=), on graded predictions that recorded both, and the weight the
     * evidence has earned as of today.
     */
    static void printEvidence(List<Pred> preds) {
        Map<String, List<Pred>> by = new TreeMap<>();
        for (Pred p : preds)
            if (p.graded() && p.feature("q") != null && p.feature("e") != null && EVIDENCE_RULES.equals(p.feature("x")))
                by.computeIfAbsent(p.key(), k -> new ArrayList<>()).add(p);
        if (by.isEmpty()) return;
        System.out.println("\nHAS THE EVIDENCE EARNED ITS SAY? (predictions weighing the current evidence, since 2.4)");
        System.out.println("  type             graded  Brier without  Brier with  weight now");
        for (var e : by.entrySet()) {
            List<Pred> ps = e.getValue();
            double q = brier(ps, x -> Double.parseDouble(x.feature("q")));
            double ev = brier(ps, x -> Double.parseDouble(x.feature("e")));
            System.out.println(String.format(Locale.ROOT, "  %-15s %7d  %13.3f  %10.3f  %9.0f%%", e.getKey(), ps.size(),
                    q, ev, 100 * evidenceWeight(preds, e.getKey())));
        }
        System.out.println(wrap("\"Without\" is the base rate blended with her first guess; \"with\" is where the "
                + "evidence (rank, momentum, trend, tone strength, days in the top 5) would have taken her. The "
                + "evidence only gets a say where it has scored better, and its weight grows with the results.", "  "));
    }

    /** Each row = one time horizon; column 0 = negative-leaning, column 1 = positive-leaning. */
    static String[][] chain(Domain d) {
        return switch (d) {
            case CONFLICT -> new String[][]{
                    {"Further escalation or retaliation around {t}{c} is the most likely near-term path, with diplomatic channels strained and civilian impact dominating coverage.",
                     "Talks, pauses or de-escalation signals around {t}{c} are the most likely near-term path, with mediators gaining visibility."},
                    {"Security responses, sanctions and emergency aid decisions spread to neighbouring states and allies, pushing up energy and shipping costs.",
                     "Fragile agreements are tested by incidents, yet humanitarian access improves and reconstruction pledges begin to take shape."},
                    {"A prolonged standoff hardens alliances, raises defence spending and leaves lasting displacement and political fallout.",
                     "A settlement, if it holds, shifts attention to monitoring, rebuilding and domestic political reckonings."}};
            case ECONOMY -> new String[][]{
                    {"Markets react nervously to {t}{c}: volatility rises and businesses delay spending and hiring decisions.",
                     "Markets react positively to {t}{c}: confidence improves and firms signal plans to invest and hire."},
                    {"Higher costs feed through to consumer prices and borrowing; policymakers face pressure to respond, and weaker sectors begin to report losses.",
                     "Easing costs and stronger demand feed through to consumers; policymakers gain room to ease conditions and healthy sectors report gains."},
                    {"If the weakness persists, slower growth and job losses invite fresh policy intervention and political blame.",
                     "If the momentum persists, growth firms up, though it may bring new worries about overheating and uneven gains."}};
            case TECH -> new String[][]{
                    {"Concerns about {t}{c} intensify: expect calls for tougher rules, security reviews and public scrutiny of the firms involved.",
                     "Interest in {t}{c} surges: expect product launches, partnerships and heavy investment from competing firms."},
                    {"Regulators and rivals respond; companies adjust products, and users begin to push back or switch where trust is damaged.",
                     "Rivals race to match; adoption widens, and early problems around cost, safety and jobs start to appear."},
                    {"New rules and standards harden into a slower, more cautious industry, with trust becoming a competitive advantage.",
                     "The technology becomes embedded in everyday services, prompting debate on regulation, skills and who captures the value."}};
            case POLITICS -> new String[][]{
                    {"Controversy around {t}{c} deepens: expect sharper rhetoric, internal party strain and demands for accountability.",
                     "Momentum builds behind {t}{c}: expect coalition-building, policy announcements and favourable polling."},
                    {"Opponents mobilise, legal or procedural challenges appear, and leaders are forced to concede ground or shift position.",
                     "Opponents regroup, concessions are traded for support, and legislation or agreements move forward."},
                    {"Lasting realignment: loyalties fracture, and the issue shapes the next electoral contest.",
                     "The outcome is consolidated into policy, but its real-world effects become the next test of public support."}};
            case CLIMATE -> new String[][]{
                    {"Severe conditions linked to {t}{c} cause disruption: emergency responses, travel and supply problems, and rising damage estimates.",
                     "Positive developments around {t}{c} attract attention: new commitments, projects and supportive public opinion."},
                    {"Insurance, infrastructure and food or energy prices feel the strain; debate over who pays and who was prepared intensifies.",
                     "Funding and projects move from announcement to delivery, with early results and some friction over costs and siting."},
                    {"Pressure grows for adaptation spending and stricter policy, with repeated events reinforcing the political case.",
                     "Cumulative progress strengthens momentum for further commitments, though gaps between pledges and results remain."}};
            case HEALTH -> new String[][]{
                    {"Worries about {t}{c} grow: expect more testing, official advisories and strained services.",
                     "Encouraging news about {t}{c} spreads: expect wider trials, approvals or rollout announcements."},
                    {"Capacity pressures, funding disputes and public anxiety rise, while experts argue over the right response.",
                     "Rollout expands, access and cost become the main issues, and early real-world data is scrutinised."},
                    {"Systemic reforms or new preventive measures follow if the pressure persists.",
                     "Benefits become measurable over time, shifting the debate to long-term funding and equity of access."}};
            default -> new String[][]{
                    {"Attention on {t}{c} sharpens and the situation worsens before it improves, drawing in more voices and stakeholders.",
                     "Attention on {t}{c} sharpens and the situation steadily improves, drawing in supportive voices and stakeholders."},
                    {"Institutions, businesses and communities adjust, and secondary effects appear in related areas.",
                     "Institutions, businesses and communities build on the progress, and beneficial secondary effects appear."},
                    {"The story settles into a new normal that shapes later decisions and is referenced in future debates.",
                     "The story settles into a new normal and is cited as precedent in future decisions."}};
        };
    }

    static String fill(String template, String label, String ctx) {
        return template.replace("{t}", "\"" + label + "\"").replace("{c}", ctx);
    }

    // ------------------------------------------------------------------ formatting

    static String joinNatural(List<String> items) {
        if (items.size() == 1) return items.get(0);
        return String.join(", ", items.subList(0, items.size() - 1)) + " and " + items.get(items.size() - 1);
    }

    static String wrap(String text, String indent) { return wrap(text, indent, indent); }

    /** Word-wrap to WRAP columns, with one indent for the first line and another for continuation lines. */
    static String wrap(String text, String first, String rest) {
        StringBuilder out = new StringBuilder();
        String indent = first;
        StringBuilder line = new StringBuilder(indent);
        for (String word : text.split(" ")) {
            if (line.length() + word.length() + 1 > WRAP && line.length() > indent.length()) {
                out.append(line.toString().stripTrailing()).append('\n');
                indent = rest;
                line = new StringBuilder(indent);
            }
            if (line.length() > indent.length()) line.append(' ');
            line.append(word);
        }
        return out.append(line).toString();
    }

    // ------------------------------------------------------------------ demo data

    // Each row: source, title, body, hours before NOW.
    static final String[][] DEMO_PORT = {
            {"demo-wire-a", "Port strike halts shipping as talks collapse", "Dockworkers walked out; supply chain delays warned across retailers", "1"},
            {"demo-wire-a", "Retailers warn of shortages as port strike enters second day", "Shipping firms reroute cargo, prices expected to rise", "2"},
            {"demo-wire-b", "Port strike threatens holiday supply, business groups say", "Business leaders fear damage to growth as shipping stalls", "2"},
            {"demo-wire-b", "Union rejects offer as port strike deepens", "Talks collapse again; shipping delays spread", "3"},
            {"demo-wire-c", "Markets slide as port strike hits shipping stocks", "Shares fall, analysts warn of inflation risk from supply delays", "3"},
            {"demo-wire-c", "Government urged to intervene in port strike", "Ministers face pressure as shortages loom and prices rise", "4"},
            {"demo-wire-a", "Port strike: what it means for prices", "Economists warn of a hit to growth if shipping delays continue", "5"},
            {"demo-wire-b", "Port strike talks resume under mediator", "Union and employers meet as shipping backlog grows", "6"},
            {"demo-wire-c", "Supermarkets ration goods as port strike drags on", "Shortages spread to fresh produce as shipping delays persist", "7"},
            {"demo-wire-a", "Port strike costs economy millions a day", "Business groups warn of lasting damage to trade", "10"}};

    static final String[][] DEMO_CHIP = {
            {"demo-wire-b", "Chipmaker unveils new AI processor", "Launch boosts investor hope in the chip sector", "9"},
            {"demo-wire-c", "Rivals race to match AI chip launch", "Chip designers promise faster processors next year", "5"},
            {"demo-wire-a", "AI chip demand lifts tech stocks", "Investors cheer record orders for the new processor", "4"},
            {"demo-wire-b", "Regulators review AI chip export rules", "Officials weigh security concerns over processor sales", "11"},
            {"demo-wire-c", "Cloud firms sign deals for AI chip capacity", "Data centre operators agree multi-year processor orders", "2"}};

    static final String[][] DEMO_STORM = {
            {"demo-wire-a", "Storm warnings issued as heavy rain sweeps north", "Forecasters warn of flooding and high winds", "1"},
            {"demo-wire-b", "Flood alerts in place as storm brings travel chaos", "Roads closed and trains cancelled across the region", "2"},
            {"demo-wire-c", "Storm damage leaves thousands without power", "Engineers work overnight to restore electricity", "3"},
            {"demo-wire-a", "Rail services suspended as storm batters coast", "Operators urge passengers not to travel", "5"},
            {"demo-wire-b", "Councils open rest centres as storm floods homes", "Residents evacuated as river levels rise", "6"},
            {"demo-wire-c", "Insurers brace for storm claims", "Damage estimates climb as the clean-up begins", "8"}};

    static final String[][] DEMO_FILLER = {
            {"demo-wire-c", "Council approves new cycling scheme", "Residents welcome plan", "12"},
            {"demo-wire-a", "Local team wins cup final", "Fans celebrate record crowd", "14"},
            {"demo-wire-b", "Museum reopens after restoration", "Visitors praise restored gallery", "16"}};

    /**
     * Synthetic headlines that change from day to day, so --demo with --asof shows a storyline: a port
     * strike that slowly fades, a steady AI chip story, and a storm that breaks on day 2 and grows.
     * The mix is random but reproducible: the same date always gives the same headlines.
     */
    static List<Article> demoArticles() {
        int day = Math.floorMod(ChronoUnit.DAYS.between(DEMO_START, TODAY), 14);
        Random rnd = new Random(TODAY.toEpochDay());
        List<Article> out = new ArrayList<>();
        addDemo(out, DEMO_PORT, Math.max(0.35, 0.95 - 0.07 * day), rnd);
        addDemo(out, DEMO_CHIP, 0.75, rnd);
        addDemo(out, DEMO_STORM, day < 2 ? 0 : Math.min(0.95, 0.55 + 0.15 * (day - 2)), rnd);
        addDemo(out, DEMO_FILLER, 1.0, rnd);
        return out;
    }

    static void addDemo(List<Article> out, String[][] rows, double p, Random rnd) {
        for (String[] r : rows)
            if (rnd.nextDouble() < p)
                out.add(new Article(r[0], r[1], r[2], NOW.minus(Duration.ofHours(Long.parseLong(r[3]))), ""));
    }

    // ================================================================== Swing GUI (--gui)

    /**
     * The desktop window. It reads the same data directory as the terminal version and never writes to it,
     * so it is safe to keep open while a scheduled run saves new results; it reloads when that happens.
     */
    static final class Gui {
        static final Color INK = new Color(0x1f2937), MUTED = new Color(0x6b7280), GRID = new Color(0xe5e7eb),
                AXIS = new Color(0x9ca3af), CASSANDRA = new Color(0x2563eb), RAW = new Color(0x93b4f5),
                BASE = new Color(0x4b5563), COIN = new Color(0xc0c4cc), GOOD = new Color(0x1e7b3a),
                BAD = new Color(0xb42318);

        static final int MIN_TYPE_SKILL = 10; // comparable predictions before a type's skill is coloured

        final JFrame frame = new JFrame("Cassandra");
        final JLabel folderLabel = new JLabel();
        final JLabel status = new JLabel(" ");
        final JPanel todayHost = new JPanel(new BorderLayout());
        final JPanel accuracyHost = new JPanel(new BorderLayout());
        final Ledger ledger = new Ledger(frame);
        final StoryHistory stories = new StoryHistory(this);
        final JTabbedPane tabs = new JTabbedPane();
        final JButton choose = new JButton("Choose…");
        Path dir;
        Path liveDir, demoDir;    // the folders for each mode; demo runs never write to the live folder
        boolean demoMode;
        final RunPanel runPanel;
        final SettingsPanel settingsPanel;
        long lastModified = Long.MIN_VALUE;
        String selectedTerm;   // the story picked on the Today tab, kept across reloads

        /** Everything the window shows, read from the data folder in one go. Any part may be missing. */
        record Loaded(Accuracy accuracy, Latest latest, List<HistRow> history, Map<String, Pred> preds,
                      Settings settings) {}

        Gui(Path dir) { this(dir, false); }

        Gui(Path dir, boolean demo) {
            this.dir = dir;
            this.demoMode = demo;
            this.liveDir = demo ? Paths.get("cassandra-data") : dir;
            this.demoDir = demo ? dir : Paths.get("cassandra-demo-data");
            this.runPanel = new RunPanel(this);
            this.settingsPanel = new SettingsPanel(this);
            frame.setDefaultCloseOperation(WindowConstants.EXIT_ON_CLOSE);

            JPanel bar = new JPanel(new BorderLayout(12, 0));
            bar.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
            JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            left.add(new JLabel("Data folder:"));
            folderLabel.setFont(folderLabel.getFont().deriveFont(Font.BOLD));
            left.add(folderLabel);
            choose.addActionListener(e -> chooseFolder());
            JButton reload = new JButton("Reload");
            reload.addActionListener(e -> reload());
            left.add(choose);
            left.add(reload);
            bar.add(left, BorderLayout.WEST);
            status.setForeground(MUTED);
            bar.add(status, BorderLayout.EAST);

            tabs.addTab("Today", todayHost);
            tabs.addTab("Accuracy", accuracyHost);
            tabs.addTab("Predictions", ledger);
            tabs.addTab("Story history", stories);
            tabs.addTab("Run", runPanel);
            tabs.addTab("Settings", settingsPanel);
            frame.getContentPane().add(bar, BorderLayout.NORTH);
            frame.getContentPane().add(tabs, BorderLayout.CENTER);

            // About box: Help menu everywhere, plus the application menu's About item on a Mac
            JMenuBar menus = new JMenuBar();
            JMenu help = new JMenu("Help");
            JMenuItem about = new JMenuItem("About Cassandra");
            about.addActionListener(e -> showAbout());
            help.add(about);
            menus.add(help);
            frame.setJMenuBar(menus);
            if (java.awt.Desktop.isDesktopSupported()
                    && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.APP_ABOUT))
                java.awt.Desktop.getDesktop().setAboutHandler(e -> showAbout());
            frame.setSize(1120, 900);
            frame.setMinimumSize(new Dimension(980, 600));
            frame.setLocationRelativeTo(null);

            // pick up new grades when a scheduled run saves while the window is open
            new javax.swing.Timer(5000, e -> { if (modified() != lastModified) reload(); }).start();
            reload();
        }

        /** Newest change to the files the window shows; a change triggers a reload. */
        long modified() {
            long m = -1;
            for (String f : List.of("predictions.tsv", LATEST, CONFIG))
                try { m = Math.max(m, Files.getLastModifiedTime(dir.resolve(f)).toMillis()); }
                catch (IOException ignored) { /* file not there yet */ }
            return m;
        }

        void chooseFolder() {
            JFileChooser fc = new JFileChooser(dir.toAbsolutePath().toFile());
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            fc.setDialogTitle("Choose a Cassandra data folder (the one holding predictions.tsv)");
            if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
                dir = fc.getSelectedFile().toPath();
                if (demoMode) demoDir = dir; else liveDir = dir;
                reload();
            }
        }

        /** Switch between live and demo mode; each has its own data folder. */
        void setDemoMode(boolean demo) {
            if (demo == demoMode) return;
            demoMode = demo;
            dir = demo ? demoDir : liveDir;
            selectedTerm = null;
            reload();
        }

        void reload() {
            String full = dir.toAbsolutePath().normalize().toString();
            folderLabel.setText(full.length() <= 48 ? full : "…" + full.substring(full.length() - 47));
            folderLabel.setToolTipText(full);
            lastModified = modified();
            status.setText("Loading…");
            Path from = dir;
            new SwingWorker<Loaded, Void>() {
                @Override protected Loaded doInBackground() {
                    boolean any = Files.exists(from.resolve("predictions.tsv"));
                    List<Pred> preds = any ? loadPreds(from) : List.of();
                    Map<String, Pred> byId = new HashMap<>();
                    for (Pred p : preds) byId.put(p.id(), p);
                    return new Loaded(any ? computeAccuracy(preds, from) : null, loadLatest(from),
                            loadHistory(from), byId, loadSettings(from));
                }
                @Override protected void done() {
                    Loaded l;
                    try { l = get(); } catch (Exception ex) {
                        l = new Loaded(null, null, List.of(), Map.of(), Settings.defaults());
                    }
                    if (!from.equals(dir)) return;   // the folder changed while loading; a newer reload follows
                    frame.setTitle(demoMode ? "Cassandra (demo data)" : "Cassandra");
                    runPanel.setData(from, l.history(), l.preds().values());
                    settingsPanel.setData(from, l.settings());
                    show(todayHost, todayView(l));
                    show(accuracyHost, accuracyView(l.accuracy()));
                    ledger.setData(l.preds().values());
                    stories.setData(l.history(), l.preds().values(), l.latest());
                    Accuracy a = l.accuracy();
                    status.setText(a == null ? "No predictions in this folder" : String.format(Locale.ROOT,
                            "%d predictions: %d graded, %d pending, %d void", a.logged(), a.graded().size(),
                            a.pending(), a.voided()));
                }
            }.execute();
        }

        static void show(JPanel host, JComponent view) {
            host.removeAll();
            host.add(view, BorderLayout.CENTER);
            host.revalidate();
            host.repaint();
        }

        // ---------------------------------------------------------------- Today tab

        static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK);
        static final DateTimeFormatter LONG_DAY = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.UK);
        static final Color SELECTED = new Color(0x2563eb), BAND = new Color(37, 99, 235, 40);

        JComponent todayView(Loaded data) {
            Latest l = data.latest();
            if (l == null)
                return message(data.accuracy() == null ? "No runs in this folder yet." : "No snapshot of the latest run yet.",
                        data.accuracy() == null
                                ? "Run Cassandra, or choose the folder that holds her data (cassandra-data by default, "
                                + "cassandra-demo-data for --demo)."
                                : "Each run now saves what it found to latest-run.tsv for this tab. It will appear "
                                + "after Cassandra's next run.");

            List<SnapStory> stories = l.stories();
            SnapStory chosen = stories.stream().filter(s -> s.term().equals(selectedTerm)).findFirst()
                    .orElse(stories.get(0));
            selectedTerm = chosen.term();

            JPanel page = new Page();
            page.setLayout(new BorderLayout(0, 12));
            page.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
            page.add(runHeader(l), BorderLayout.NORTH);

            // left: one card per story; right: the selected story's coverage chart and headlines
            JPanel cards = new JPanel();
            cards.setLayout(new BoxLayout(cards, BoxLayout.Y_AXIS));
            JPanel chartHost = new JPanel(new BorderLayout());
            JPanel headlineHost = new JPanel(new BorderLayout());
            List<StoryCard> all = new ArrayList<>();
            for (SnapStory s : stories) {
                List<Pred> ps = l.predictionIds().stream().map(data.preds()::get).filter(Objects::nonNull)
                        .filter(p -> p.term().equals(s.term())).toList();
                StoryCard card = new StoryCard(s, ps);
                all.add(card);
                cards.add(card);
                cards.add(Box.createVerticalStrut(10));
            }
            Runnable[] select = new Runnable[1];
            for (StoryCard card : all)
                card.addMouseListener(new java.awt.event.MouseAdapter() {
                    @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                        selectedTerm = card.story.term();
                        select[0].run();
                        if (e.getClickCount() == 2) showStory(card.story.term());   // double-click: its history
                    }
                });
            select[0] = () -> {
                SnapStory s = all.stream().map(c -> c.story).filter(x -> x.term().equals(selectedTerm))
                        .findFirst().orElse(stories.get(0));
                for (StoryCard c : all) c.setSelected(c.story == s);
                show(chartHost, card(new CoverageChart(s, coverage(data.history(), s, l.date()), l.date())));
                show(headlineHost, headlines(s));
            };
            select[0].run();

            JPanel right = new JPanel(new BorderLayout(0, 12));
            right.add(chartHost, BorderLayout.CENTER);
            right.add(headlineHost, BorderLayout.SOUTH);

            JPanel cols = new JPanel(new java.awt.GridBagLayout());
            java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
            g.fill = java.awt.GridBagConstraints.BOTH;
            g.gridy = 0;
            g.weighty = 1;
            g.gridx = 0;
            g.weightx = 0.46;
            JPanel cardCol = new JPanel(new BorderLayout());
            cardCol.add(cards, BorderLayout.NORTH);
            cols.add(cardCol, g);
            g.gridx = 1;
            g.weightx = 0.54;
            g.insets = new Insets(0, 12, 0, 0);
            cols.add(right, g);
            page.add(cols, BorderLayout.CENTER);
            page.add(scenarioPanel(l), BorderLayout.SOUTH);

            return scrollPage(page);
        }

        JComponent runHeader(Latest l) {
            JPanel p = new JPanel(new BorderLayout(0, 4));
            JLabel h = new JLabel("Latest run: " + l.date().format(LONG_DAY));
            h.setFont(h.getFont().deriveFont(Font.BOLD, 20f));
            h.setForeground(INK);
            p.add(h, BorderLayout.NORTH);
            String sub = String.format(Locale.ROOT, "%d headlines. Top story's domain: %s. Click a story to see its "
                    + "coverage chart and headlines.", l.headlines(), l.domain().name().toLowerCase());
            p.add(wrapped(sub, MUTED), BorderLayout.CENTER);

            long age = ChronoUnit.DAYS.between(l.date(), LocalDate.now(ZoneOffset.UTC));
            if (age >= 2) {
                JPanel warn = new JPanel(new BorderLayout());
                warn.setBackground(new Color(0xf9eeda));
                warn.setBorder(BorderFactory.createEmptyBorder(8, 12, 8, 12));
                warn.add(wrapped("This run is " + age + " days old. Cassandra may not have run since: check your "
                        + "scheduled job. Predictions not graded within " + GRACE_DAYS + " days of falling due are "
                        + "voided.", new Color(0x8a5a00)), BorderLayout.CENTER);
                p.add(warn, BorderLayout.SOUTH);
            }
            return p;
        }

        static String shortStatement(Pred p) {
            String due = p.due().format(DAY);
            return switch (p.kind()) {
                case "TOP5" -> (inTopFive(p) ? "Still in" : "In") + " the top 5 on " + due;
                case "SHARE_UP" -> "A bigger share than today's "
                        + String.format(Locale.ROOT, "%.0f%%", Double.parseDouble(p.param()) * 100) + " on " + due;
                case "TONE_PERSIST" -> "Coverage still " + (p.param().equals("NEG") ? "negative" : "positive")
                        + " on " + due;
                case "TONE_HOLDS" -> "In the news and still " + (p.param().equals("NEG") ? "negative" : "positive")
                        + " on " + due;
                default -> p.kind() + " on " + due;
            };
        }

        /** One story: its headline numbers and the predictions made about it. Click to select. */
        @SuppressWarnings("serial")
        static final class StoryCard extends JPanel {
            final SnapStory story;

            StoryCard(SnapStory s, List<Pred> preds) {
                this.story = s;
                setLayout(new BorderLayout(0, 8));
                setBackground(Color.WHITE);
                setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
                setSelected(false);

                JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
                top.setOpaque(false);
                JLabel rank = new JLabel(String.valueOf(s.rank()));
                rank.setFont(rank.getFont().deriveFont(Font.BOLD, 13f));
                rank.setForeground(Color.WHITE);
                rank.setOpaque(true);
                rank.setBackground(INK);
                rank.setBorder(BorderFactory.createEmptyBorder(2, 7, 2, 7));
                top.add(rank);
                JLabel name = new JLabel(s.label());
                name.setFont(name.getFont().deriveFont(Font.BOLD, 17f));
                name.setForeground(INK);
                top.add(name);
                if (s.isNew()) {
                    JLabel chip = new JLabel("new today");
                    chip.setFont(chip.getFont().deriveFont(Font.BOLD, 11f));
                    chip.setForeground(new Color(0x5b3cc4));
                    chip.setOpaque(true);
                    chip.setBackground(new Color(0xefedff));
                    chip.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
                    top.add(chip);
                }
                if (s.topic()) {
                    JLabel chip = new JLabel("perennial topic");
                    chip.setToolTipText("In the top 10 on most days of the last two weeks. Claims about it are often "
                            + "easier than claims about news stories.");
                    chip.setFont(chip.getFont().deriveFont(Font.BOLD, 11f));
                    chip.setForeground(new Color(0x6b5a1e));
                    chip.setOpaque(true);
                    chip.setBackground(new Color(0xf6efd6));
                    chip.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
                    top.add(chip);
                }

                String facts = String.format(Locale.ROOT, "%.0f%% of headlines · %d articles · tone %s "
                        + "(%+.1f) · momentum %s", s.share() * 100, s.articles(), s.tone().name().toLowerCase(),
                        s.net(), s.momentum());
                JPanel head = new JPanel(new BorderLayout(0, 4));
                head.setOpaque(false);
                head.add(top, BorderLayout.NORTH);
                JLabel f = new JLabel(facts);
                f.setForeground(MUTED);
                f.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 0));
                head.add(f, BorderLayout.CENTER);
                add(head, BorderLayout.NORTH);

                JPanel rows = new JPanel(new java.awt.GridBagLayout());
                rows.setOpaque(false);
                java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
                g.insets = new Insets(3, 8, 3, 4);
                g.anchor = java.awt.GridBagConstraints.WEST;
                int y = 0;
                for (Pred p : preds) {
                    g.gridy = y++;
                    g.gridx = 0;
                    g.weightx = 1;
                    g.fill = java.awt.GridBagConstraints.HORIZONTAL;
                    JLabel t = new JLabel(shortStatement(p));
                    t.setForeground(INK);
                    t.setToolTipText(statement(p));
                    rows.add(t, g);
                    g.gridx = 1;
                    g.weightx = 0;
                    g.fill = java.awt.GridBagConstraints.NONE;
                    rows.add(new ProbBar(p), g);
                    g.gridx = 2;
                    JLabel st = new JLabel(switch (p.outcome()) {
                        case "TRUE" -> "came true";
                        case "FALSE" -> "didn't happen";
                        case "VOID" -> "void";
                        default -> "pending";
                    });
                    st.setForeground(p.outcome().equals("TRUE") ? GOOD : p.outcome().equals("FALSE") ? BAD : MUTED);
                    st.setFont(st.getFont().deriveFont(11.5f));
                    st.setPreferredSize(new Dimension(80, st.getPreferredSize().height));
                    rows.add(st, g);
                }
                if (preds.isEmpty()) {
                    JLabel none = new JLabel("No predictions saved for this story.");
                    none.setForeground(MUTED);
                    rows.add(none, g);
                }
                add(rows, BorderLayout.CENTER);
            }

            void setSelected(boolean on) {
                setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(on ? SELECTED : GRID, on ? 2 : 1),
                        BorderFactory.createEmptyBorder(on ? 9 : 10, on ? 7 : 8, on ? 9 : 10, on ? 7 : 8)));
            }

            @Override public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
            }
        }

        /** A probability as a short horizontal bar with its percentage. */
        @SuppressWarnings("serial")
        static final class ProbBar extends JComponent {
            final Pred p;

            ProbBar(Pred p) {
                this.p = p;
                setPreferredSize(new Dimension(122, 18));
                setToolTipText(p.feature("w") != null
                        ? "From the " + explainEvidence(p)
                        : p.feature("n") != null
                        ? "Her first guess (" + pct(p.pRaw()) + ") blended with the base rate for this type ("
                        + pct(Double.parseDouble(p.feature("b"))) + " over " + p.feature("n")
                        + (p.feature("n").equals("1") ? " result" : " results") + "), adjusted for the evidence"
                        : p.feature("b") != null
                        ? "Started from the base rate for this type (" + pct(Double.parseDouble(p.feature("b")))
                        + "), adjusted for the evidence; her first guess was " + pct(p.pRaw())
                        : Math.abs(p.p() - p.pRaw()) > 1e-9
                        ? "Recalibrated from " + pct(p.pRaw()) + " using her track record for this type"
                        : "Her probability that this comes true");
            }

            @Override protected void paintComponent(Graphics g0) {
                Graphics2D g = smooth(g0);
                int w = 80, h = 8, y = (getHeight() - h) / 2;
                g.setColor(GRID);
                g.fillRoundRect(0, y, w, h, h, h);
                g.setColor(CASSANDRA);
                g.fillRoundRect(0, y, (int) Math.round(w * p.p()), h, h, h);
                g.setColor(INK);
                g.setFont(UIManager.getFont("Label.font").deriveFont(Font.BOLD, 12f));
                g.drawString(pct(p.p()), w + 8, y + h);
                g.dispose();
            }
        }

        /**
         * The story's daily share of headlines from the day it first appeared up to the run date, as
         * (days relative to the run date, share) pairs. A day it was out of the top 10 counts as 0, as in the trend fit.
         */
        static List<double[]> coverage(List<HistRow> history, SnapStory s, LocalDate runDate) {
            LocalDate first = s.firstSeen() == null ? runDate : s.firstSeen();
            List<double[]> pts = new ArrayList<>();
            List<LocalDate> dates = history.stream().map(HistRow::date)
                    .filter(d -> !d.isBefore(first) && !d.isAfter(runDate)).distinct().sorted().toList();
            for (LocalDate d : dates) {
                double share = history.stream().filter(r -> r.date().equals(d) && r.term().equals(s.term()))
                        .findFirst().map(HistRow::share).orElse(0.0);
                pts.add(new double[]{ChronoUnit.DAYS.between(runDate, d), share});
            }
            if (pts.isEmpty() || pts.get(pts.size() - 1)[0] != 0) pts.add(new double[]{0, s.share()});
            return pts;
        }

        JComponent headlines(SnapStory s) {
            JPanel p = new JPanel();
            p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
            p.setBackground(Color.WHITE);
            p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(GRID),
                    BorderFactory.createEmptyBorder(12, 16, 12, 16)));
            JLabel h = new JLabel("Latest headlines about “" + s.label() + "”");
            h.setFont(h.getFont().deriveFont(Font.BOLD, 14f));
            h.setForeground(INK);
            h.setAlignmentX(Component.LEFT_ALIGNMENT);
            p.add(h);
            p.add(Box.createVerticalStrut(8));
            DateTimeFormatter when = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.UK)
                    .withZone(java.time.ZoneId.systemDefault());
            boolean anyLink = false;
            for (SnapArticle a : s.headlines()) {
                boolean web = a.link().startsWith("https://") || a.link().startsWith("http://");
                anyLink |= web;
                JLabel t = new JLabel(web ? "<html><a href=''>" + escape(a.title()) + "</a></html>" : a.title());
                t.setForeground(web ? CASSANDRA : INK);
                t.setAlignmentX(Component.LEFT_ALIGNMENT);
                if (web) {
                    t.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
                    t.setToolTipText(a.link());
                    t.addMouseListener(new java.awt.event.MouseAdapter() {
                        @Override public void mouseClicked(java.awt.event.MouseEvent e) { browse(a.link()); }
                    });
                }
                p.add(t);
                JLabel meta = new JLabel(a.source() + " · " + when.format(a.published()));
                meta.setForeground(MUTED);
                meta.setFont(meta.getFont().deriveFont(11f));
                meta.setAlignmentX(Component.LEFT_ALIGNMENT);
                p.add(meta);
                p.add(Box.createVerticalStrut(6));
            }
            if (!anyLink && !s.headlines().isEmpty()) {
                JLabel note = new JLabel("These headlines have no links (demo data, or a feed that gives none).");
                note.setForeground(MUTED);
                note.setFont(note.getFont().deriveFont(Font.ITALIC, 11f));
                note.setAlignmentX(Component.LEFT_ALIGNMENT);
                p.add(note);
            }
            return p;
        }

        static String escape(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        void browse(String link) {
            try {
                if (java.awt.Desktop.isDesktopSupported()
                        && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE))
                    java.awt.Desktop.getDesktop().browse(URI.create(link));
                else
                    JOptionPane.showMessageDialog(frame, "Can't open a browser here. The link is:\n" + link);
            } catch (Exception e) {
                JOptionPane.showMessageDialog(frame, "Couldn't open " + link + "\n" + e.getMessage());
            }
        }

        JComponent scenarioPanel(Latest l) {
            JPanel p = new JPanel(new BorderLayout(0, 8));
            p.setBackground(Color.WHITE);
            p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(GRID),
                    BorderFactory.createEmptyBorder(12, 16, 12, 16)));
            JLabel h = new JLabel("What may follow for “" + l.stories().get(0).label() + "”");
            h.setFont(h.getFont().deriveFont(Font.BOLD, 14f));
            h.setForeground(INK);
            JPanel head = new JPanel(new BorderLayout(0, 2));
            head.setOpaque(false);
            head.add(h, BorderLayout.NORTH);
            head.add(wrapped("A template scenario for the top story, not a prediction: it is not graded and will sound "
                    + "plausible whatever happens. Scenario confidence: " + l.scenario().confidence().toLowerCase()
                    + ".", MUTED), BorderLayout.CENTER);
            p.add(head, BorderLayout.NORTH);

            JPanel body = new JPanel(new java.awt.GridBagLayout());
            body.setOpaque(false);
            java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
            g.anchor = java.awt.GridBagConstraints.NORTHWEST;
            g.insets = new Insets(3, 0, 3, 12);
            String[] horizons = {"Next few days", "Coming weeks", "Coming months", "If not"};
            List<String> texts = new ArrayList<>(l.scenario().steps());
            texts.add(l.scenario().alternative());
            for (int i = 0; i < texts.size() && i < horizons.length; i++) {
                g.gridy = i;
                g.gridx = 0;
                g.weightx = 0;
                g.fill = java.awt.GridBagConstraints.NONE;
                JLabel k = new JLabel(horizons[i]);
                k.setFont(k.getFont().deriveFont(Font.BOLD));
                k.setForeground(i == 3 ? MUTED : INK);
                k.setPreferredSize(new Dimension(110, k.getPreferredSize().height));
                body.add(k, g);
                g.gridx = 1;
                g.weightx = 1;
                g.fill = java.awt.GridBagConstraints.HORIZONTAL;
                body.add(wrapped(texts.get(i), i == 3 ? MUTED : INK), g);
            }
            p.add(body, BorderLayout.CENTER);
            if (!l.others().isEmpty()) {
                List<String> o = l.others().stream().map(x -> x.label() + " (" + x.articles() + ")").toList();
                p.add(wrapped("Other storylines to watch: " + String.join(", ", o) + ".", MUTED), BorderLayout.SOUTH);
            }
            return p;
        }

        /** A story's share of headlines since it appeared, with the fitted trend and its 80% range 7 days ahead. */
        @SuppressWarnings("serial")
        static final class CoverageChart extends JComponent {
            final SnapStory s;
            final List<double[]> pts;
            final LocalDate runDate;

            CoverageChart(SnapStory s, List<double[]> pts, LocalDate runDate) {
                this.s = s;
                this.pts = pts;
                this.runDate = runDate;
                setPreferredSize(new Dimension(520, 330));
            }

            @Override protected void paintComponent(Graphics g0) {
                Graphics2D g = smooth(g0);
                int w = getWidth(), h = getHeight();
                Forecast fc = s.fc();
                String sub;
                if (fc != null)
                    sub = String.format(Locale.ROOT, "Trend since %s: %+.1f points a day. Shaded: 80%% range ahead.",
                            s.firstSeen().format(DAY), fc.slope() * 100);
                else if (s.isNew())
                    sub = "New today: no trend until it has 3 days of data.";
                else if (s.firstSeen() != null)
                    sub = "First seen " + s.firstSeen().format(DAY) + ": a trend needs 3 days of data.";
                else
                    sub = "Not enough run history yet to fit a trend.";
                title(g, "Share of headlines: “" + s.label() + "”", sub, 16, 24);
                Font small = UIManager.getFont("Label.font").deriveFont(11f);
                g.setFont(small);

                int left = 50, right = 46, top = 72, bottom = 40;
                int x0 = left, x1 = w - right, y0 = top, y1 = h - bottom;
                double minX = Math.min(-1, pts.get(0)[0]), maxX = fc != null ? 7 : 0.5;
                double hi = pts.stream().mapToDouble(p -> p[1]).max().orElse(0.1);
                if (fc != null)
                    for (int d = 0; d <= 7; d++) hi = Math.max(hi, clamp(fc.at(d) + 1.2816 * fc.predSd(d), 0, 1));
                double ymax = Math.min(1, Math.max(0.1, Math.ceil(hi * 1.1 / 0.1) * 0.1));
                java.util.function.DoubleUnaryOperator X = x -> x0 + (x1 - x0) * (x - minX) / (maxX - minX);
                java.util.function.DoubleUnaryOperator Y = v -> y1 - (y1 - y0) * v / ymax;

                double step = ymax > 0.5 ? 0.2 : 0.1;
                for (double t = 0; t <= ymax + 1e-9; t += step) {
                    int y = (int) Y.applyAsDouble(t);
                    g.setColor(GRID);
                    g.drawLine(x0, y, x1, y);
                    g.setColor(MUTED);
                    textRight(g, String.format(Locale.ROOT, "%.0f%%", t * 100), x0 - 6, y + 4);
                }
                int span = (int) (maxX - minX);
                int every = Math.max(1, (int) Math.ceil(span / 7.0));
                for (int d = (int) Math.ceil(minX); d <= (int) maxX; d++) {
                    if (d != 0 && Math.floorMod(d, every) != 0) continue;
                    int x = (int) X.applyAsDouble(d);
                    g.setColor(d == 0 ? INK : MUTED);
                    textCentre(g, runDate.plusDays(d).format(DateTimeFormatter.ofPattern("d MMM", Locale.UK)), x, y1 + 16);
                }

                // run date
                int xr = (int) X.applyAsDouble(0);
                g.setColor(AXIS);
                g.setStroke(DASHED);
                g.drawLine(xr, y0, xr, y1);
                g.setStroke(new BasicStroke(1f));
                g.setColor(MUTED);
                textCentre(g, "run date", xr, y0 - 4);

                if (fc != null) {
                    // 80% range ahead, then the fitted line (solid over the data, dashed ahead)
                    java.awt.geom.Path2D band = new java.awt.geom.Path2D.Double();
                    for (int i = 0; i <= 28; i++) {
                        double d = i / 4.0, v = clamp(fc.at(d) + 1.2816 * fc.predSd(d), 0, 1);
                        if (i == 0) band.moveTo(X.applyAsDouble(d), Y.applyAsDouble(v));
                        else band.lineTo(X.applyAsDouble(d), Y.applyAsDouble(v));
                    }
                    for (int i = 28; i >= 0; i--) {
                        double d = i / 4.0, v = clamp(fc.at(d) - 1.2816 * fc.predSd(d), 0, 1);
                        band.lineTo(X.applyAsDouble(d), Y.applyAsDouble(v));
                    }
                    band.closePath();
                    g.setColor(BAND);
                    g.fill(band);
                    g.setColor(AXIS);
                    g.setStroke(new BasicStroke(1.5f));
                    g.drawLine((int) X.applyAsDouble(pts.get(0)[0]), (int) Y.applyAsDouble(clamp(fc.at(pts.get(0)[0]), 0, 1)),
                            xr, (int) Y.applyAsDouble(clamp(fc.at(0), 0, 1)));
                    g.setColor(CASSANDRA);
                    g.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f,
                            new float[]{6f, 4f}, 0f));
                    g.drawLine(xr, (int) Y.applyAsDouble(clamp(fc.at(0), 0, 1)),
                            (int) X.applyAsDouble(7), (int) Y.applyAsDouble(clamp(fc.at(7), 0, 1)));
                    g.setStroke(new BasicStroke(1.5f));
                    for (int d : new int[]{3, 7}) {
                        double v = clamp(fc.at(d), 0, 1);
                        int x = (int) X.applyAsDouble(d), y = (int) Y.applyAsDouble(v);
                        g.setColor(Color.WHITE);
                        g.fillOval(x - 4, y - 4, 8, 8);
                        g.setColor(CASSANDRA);
                        g.drawOval(x - 4, y - 4, 8, 8);
                        g.setColor(INK);
                        textCentre(g, String.format(Locale.ROOT, "≈%.0f%%", v * 100), x, y - 9);
                    }
                }

                // observed shares
                java.awt.geom.Path2D line = new java.awt.geom.Path2D.Double();
                for (int i = 0; i < pts.size(); i++) {
                    double x = X.applyAsDouble(pts.get(i)[0]), y = Y.applyAsDouble(pts.get(i)[1]);
                    if (i == 0) line.moveTo(x, y); else line.lineTo(x, y);
                }
                g.setColor(INK);
                g.setStroke(new BasicStroke(2f));
                g.draw(line);
                for (double[] p : pts) {
                    double x = X.applyAsDouble(p[0]), y = Y.applyAsDouble(p[1]);
                    g.fill(new java.awt.geom.Ellipse2D.Double(x - 3.5, y - 3.5, 7, 7));
                }
                double[] last = pts.get(pts.size() - 1);
                g.setFont(small.deriveFont(Font.BOLD));
                g.drawString(String.format(Locale.ROOT, "%.0f%%", last[1] * 100),
                        (int) X.applyAsDouble(last[0]) - 30, (int) Y.applyAsDouble(last[1]) - 8);
                g.dispose();
            }
        }

        // ---------------------------------------------------------------- Accuracy tab

        JComponent accuracyView(Accuracy a) {
            if (a == null)
                return message("No predictions in this folder yet.",
                        "Run Cassandra a few times, or choose the folder that holds her predictions.tsv "
                                + "(cassandra-data by default, cassandra-demo-data for --demo).");
            if (a.graded().isEmpty())
                return message("Nothing has been graded yet.", a.logged() + " predictions are logged. They fall due 3 "
                        + "and 7 days after they are made, so the first scores appear after a few daily runs.");

            JPanel page = new Page();
            page.setLayout(new BorderLayout(0, 12));
            page.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

            JPanel head = new JPanel(new BorderLayout(0, 10));
            head.add(banner(a), BorderLayout.NORTH);
            head.add(tiles(a), BorderLayout.CENTER);
            page.add(head, BorderLayout.NORTH);

            JPanel charts = new JPanel(new GridLayout(1, 2, 12, 0));
            charts.add(card(new ReliabilityChart(a)));
            charts.add(card(new BrierChart(a)));
            page.add(charts, BorderLayout.CENTER);
            page.add(typeTable(a), BorderLayout.SOUTH);

            return scrollPage(page);
        }

        /**
         * A page that always fits the window's width, stretches to fill a tall window, and scrolls
         * vertically rather than squashing the charts when the window is short.
         */
        @SuppressWarnings("serial")
        static final class Page extends JPanel implements Scrollable {
            @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
            @Override public int getScrollableUnitIncrement(java.awt.Rectangle r, int o, int d) { return 16; }
            @Override public int getScrollableBlockIncrement(java.awt.Rectangle r, int o, int d) { return r.height; }
            @Override public boolean getScrollableTracksViewportWidth() { return true; }
            @Override public boolean getScrollableTracksViewportHeight() {
                return getParent() instanceof JViewport v && v.getHeight() > getPreferredSize().height;
            }
        }

        JComponent banner(Accuracy a) {
            int nComp = a.comparable().size();
            String head, sub;
            Color bg, fg;
            switch (a.verdict()) {
                case BEATING -> {
                    head = "Beating the base rate";
                    sub = "Her probabilities carry information beyond \"what usually happens\", by more than luck "
                            + "alone would easily explain.";
                    bg = new Color(0xe5f4e4); fg = GOOD;
                }
                case WORSE -> {
                    head = "Worse than the base rate";
                    sub = "Simply forecasting how often each type of claim usually comes true would do better. "
                            + "Treat her probabilities with suspicion.";
                    bg = new Color(0xfbebeb); fg = BAD;
                }
                case UNCLEAR -> {
                    head = "No clear edge over the base rate";
                    sub = "Any difference between her and the base-rate forecaster is within what luck alone "
                            + "could produce.";
                    bg = new Color(0xf9eeda); fg = new Color(0x8a5a00);
                }
                default -> {
                    head = "Too early to judge";
                    sub = String.format(Locale.ROOT, "Only %d prediction(s) can be compared with the base-rate "
                            + "forecaster so far; a verdict needs %d.", nComp, MIN_FOR_VERDICT);
                    bg = new Color(0xf0efec); fg = INK;
                }
            }
            if (a.ci() != null)
                sub += String.format(Locale.ROOT, " Skill score %s over %d comparable predictions (90%% interval "
                        + "%+.2f to %+.2f).", num(a.skill(), "%+.2f"), nComp, a.ci()[0], a.ci()[1]);
            else if (nComp > 0)
                sub += " Provisional skill score: " + num(a.skill(), "%+.2f") + ".";

            JPanel p = new JPanel(new BorderLayout(0, 4));
            p.setBackground(bg);
            p.setBorder(BorderFactory.createEmptyBorder(12, 16, 12, 16));
            JLabel h = new JLabel(head);
            h.setFont(h.getFont().deriveFont(Font.BOLD, 20f));
            h.setForeground(fg);
            p.add(h, BorderLayout.NORTH);
            p.add(wrapped(sub, INK), BorderLayout.CENTER);
            return p;
        }

        JComponent tiles(Accuracy a) {
            JPanel p = new JPanel(new GridLayout(1, 4, 12, 0));
            p.add(tile("Skill vs base rate", num(a.skill(), "%+.2f"),
                    a.ci() == null ? "provisional" : String.format(Locale.ROOT, "90%% interval %+.2f to %+.2f",
                            a.ci()[0], a.ci()[1]),
                    // a provisional score is shown in grey: colouring it would claim more than the data supports
                    a.ci() == null || Double.isNaN(a.skill()) ? MUTED : a.skill() > 0 ? GOOD : BAD));
            p.add(tile("Brier score", String.format(Locale.ROOT, "%.3f", a.bCass()),
                    "all " + a.graded().size() + " graded · 0 is perfect", INK));
            p.add(tile("Coin flip would score", String.format(Locale.ROOT, "%.3f", a.bCoin()),
                    "always 50% · the bare minimum to beat", MUTED));
            double d = a.bCass() - a.bRaw();
            p.add(tile("Recalibration", a.recalibrated() == 0 ? "not yet" : String.format(Locale.ROOT, "%+.3f", d),
                    a.recalibrated() == 0 ? "no graded prediction recalibrated"
                            : String.format(Locale.ROOT, "Brier %.3f → %.3f (%s)", a.bRaw(), a.bCass(),
                            d < 0 ? "better" : d > 0 ? "worse" : "same"),
                    a.recalibrated() == 0 ? MUTED : d < 0 ? GOOD : d > 0 ? BAD : INK));
            return p;
        }

        JComponent tile(String title, String value, String caption, Color valueColor) {
            JPanel p = new JPanel(new BorderLayout(0, 2));
            p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(GRID),
                    BorderFactory.createEmptyBorder(10, 12, 10, 12)));
            p.setBackground(Color.WHITE);
            JLabel t = new JLabel(title);
            t.setForeground(MUTED);
            JLabel v = new JLabel(value);
            v.setFont(v.getFont().deriveFont(Font.BOLD, 24f));
            v.setForeground(valueColor);
            JLabel c = new JLabel(caption);
            c.setForeground(MUTED);
            c.setFont(c.getFont().deriveFont(11f));
            p.add(t, BorderLayout.NORTH);
            p.add(v, BorderLayout.CENTER);
            p.add(c, BorderLayout.SOUTH);
            return p;
        }

        JComponent typeTable(Accuracy a) {
            String[] cols = {"Prediction type", "Graded", "Came true", "Avg forecast", "Brier", "Skill vs base rate",
                    "Compared on"};
            Object[][] rows = new Object[a.types().size()][];
            for (int i = 0; i < rows.length; i++) {
                TypeRow t = a.types().get(i);
                rows[i] = new Object[]{describeType(t.key()), t.n(), pct(t.hitRate()), pct(t.avgForecast()),
                        String.format(Locale.ROOT, "%.3f", t.brier()), num(t.skill(), "%+.2f"), t.comparable()};
            }
            JTable table = new JTable(new javax.swing.table.DefaultTableModel(rows, cols) {
                @Override public boolean isCellEditable(int r, int c) { return false; }
            });
            table.setRowHeight(24);
            table.setShowVerticalLines(false);
            table.setGridColor(GRID);
            table.getColumnModel().getColumn(0).setPreferredWidth(330);
            javax.swing.table.DefaultTableCellRenderer right = new javax.swing.table.DefaultTableCellRenderer() {
                @Override public Component getTableCellRendererComponent(JTable tb, Object v, boolean sel,
                                                                         boolean focus, int r, int c) {
                    Component comp = super.getTableCellRendererComponent(tb, v, sel, focus, r, c);
                    setHorizontalAlignment(SwingConstants.RIGHT);
                    if (!sel) {
                        TypeRow t = a.types().get(tb.convertRowIndexToModel(r));
                        double s = t.skill();
                        // skill on a handful of predictions is noise: grey until there are MIN_TYPE_SKILL of them
                        comp.setForeground(c != 5 || Double.isNaN(s) ? INK : t.comparable() < MIN_TYPE_SKILL ? MUTED
                                : s > 0.02 ? GOOD : s < -0.02 ? BAD : INK);
                    }
                    return comp;
                }
            };
            for (int c = 1; c < cols.length; c++) table.getColumnModel().getColumn(c).setCellRenderer(right);

            JScrollPane sp = new JScrollPane(table);
            sp.setPreferredSize(new Dimension(100, table.getRowHeight() * (rows.length + 1) + 6));
            JPanel p = new JPanel(new BorderLayout(0, 6));
            p.add(sp, BorderLayout.CENTER);
            p.add(wrapped("Skill: above 0 means better than the base-rate forecaster, which knows how often each type "
                    + "of claim has come true so far. A type that is almost always true is easy to score well on; "
                    + "skill shows whether Cassandra does better than simply knowing that. Skill is grey until a type "
                    + "has " + MIN_TYPE_SKILL + " comparable predictions. Hover the charts for details.",
                    MUTED), BorderLayout.SOUTH);
            return p;
        }

        static String describeType(String key) {
            return typeLabel(key) + "  (" + key + ")";
        }

        // ---------------------------------------------------------------- Story history tab

        /** Open the Story history tab on one story. */
        void showStory(String term) {
            stories.select(term);
            tabs.setSelectedComponent(stories);
        }

        /** Open the Predictions tab showing only one story's predictions. */
        void showInLedger(String label) {
            ledger.status.setSelectedIndex(0);
            ledger.type.setSelectedIndex(0);
            ledger.search.setText(label);
            tabs.setSelectedComponent(ledger);
        }

        /** One story across all runs: when it was in the top 10, how high, and how many predictions it drew. */
        record StoryStat(String term, String label, LocalDate first, LocalDate last, int days, int bestRank,
                         int predictions, int graded, int hits) {}

        /**
         * Pick any story Cassandra has tracked and see its share of headlines and rank over time, with the
         * predictions made about it on the same timeline. Built once; selection and search survive reloads.
         */
        @SuppressWarnings("serial")
        static final class StoryHistory extends JPanel {
            static final String[] COLS = {"Story", "Days", "Best", "Last seen", "Predictions"};
            static final DateTimeFormatter D = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK);

            final Gui gui;
            List<StoryStat> stats = new ArrayList<>();
            List<HistRow> history = List.of();
            List<Pred> preds = List.of();
            String selected;

            final javax.swing.table.AbstractTableModel model = new javax.swing.table.AbstractTableModel() {
                @Override public int getRowCount() { return stats.size(); }
                @Override public int getColumnCount() { return COLS.length; }
                @Override public String getColumnName(int c) { return COLS[c]; }
                @Override public Class<?> getColumnClass(int c) {
                    return c == 0 ? String.class : c == 3 ? LocalDate.class : Integer.class;
                }
                @Override public Object getValueAt(int r, int c) {
                    StoryStat s = stats.get(r);
                    return switch (c) {
                        case 0 -> s.label();
                        case 1 -> s.days();
                        case 2 -> s.bestRank();
                        case 3 -> s.last();
                        default -> s.predictions();
                    };
                }
            };
            final JTable list = new JTable(model);
            final javax.swing.table.TableRowSorter<javax.swing.table.TableModel> sorter =
                    new javax.swing.table.TableRowSorter<>(model);
            final JTextField search = new JTextField(14);
            final JPanel detail = new JPanel(new BorderLayout());
            final java.awt.CardLayout cards = new java.awt.CardLayout();
            final JPanel body = new JPanel(cards);
            boolean updating;

            StoryHistory(Gui gui) {
                this.gui = gui;
                setLayout(new BorderLayout());
                setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

                // left: searchable list of every story that has been in the top 10
                list.setRowSorter(sorter);
                list.setRowHeight(24);
                list.setShowVerticalLines(false);
                list.setGridColor(GRID);
                list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
                list.getTableHeader().setReorderingAllowed(false);
                int[] widths = {150, 50, 50, 80, 80};
                for (int c = 0; c < widths.length; c++) list.getColumnModel().getColumn(c).setPreferredWidth(widths[c]);
                javax.swing.table.DefaultTableCellRenderer cell = new javax.swing.table.DefaultTableCellRenderer() {
                    @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel,
                                                                             boolean focus, int r, int c) {
                        Object shown = v instanceof LocalDate d ? d.format(DateTimeFormatter.ofPattern("d MMM", Locale.UK))
                                : c == 2 ? "#" + v : v;
                        super.getTableCellRendererComponent(t, shown, sel, false, r, c);
                        setHorizontalAlignment(c == 0 ? SwingConstants.LEFT : SwingConstants.RIGHT);
                        setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 6));
                        return this;
                    }
                };
                for (int c = 0; c < COLS.length; c++) list.getColumnModel().getColumn(c).setCellRenderer(cell);
                sorter.setSortKeys(List.of(new RowSorter.SortKey(3, SortOrder.DESCENDING),
                        new RowSorter.SortKey(1, SortOrder.DESCENDING)));
                list.getSelectionModel().addListSelectionListener(e -> {
                    if (updating || e.getValueIsAdjusting()) return;
                    int r = list.getSelectedRow();
                    if (r >= 0) {
                        selected = stats.get(list.convertRowIndexToModel(r)).term();
                        showDetail();
                    }
                });
                search.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                    @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { refilter(); }
                    @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { refilter(); }
                    @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { refilter(); }
                });

                JPanel left = new JPanel(new BorderLayout(0, 8));
                JPanel find = new JPanel(new BorderLayout(6, 0));
                find.add(new JLabel("Find a story:"), BorderLayout.WEST);
                find.add(search, BorderLayout.CENTER);
                left.add(find, BorderLayout.NORTH);
                JScrollPane sp = new JScrollPane(list);
                sp.getViewport().setBackground(Color.WHITE);
                left.add(sp, BorderLayout.CENTER);
                left.add(wrapped("Every story that has been in the top 10 on at least one run. Days: runs on which "
                        + "it was in the top 10. Best: its highest rank.", MUTED),
                        BorderLayout.SOUTH);
                left.setPreferredSize(new Dimension(390, 100));

                JPanel split = new JPanel(new BorderLayout(12, 0));
                split.add(left, BorderLayout.WEST);
                split.add(detail, BorderLayout.CENTER);
                body.add(split, "stories");
                body.add(message("No story history in this folder yet.",
                        "Each run records the day's top 10 stories in history.tsv. They appear here after the first run."),
                        "empty");
                add(body, BorderLayout.CENTER);
            }

            void setData(List<HistRow> hist, Collection<Pred> all, Latest latest) {
                history = hist;
                preds = new ArrayList<>(all);
                Map<String, String> labels = new HashMap<>();
                preds.stream().sorted(Comparator.comparing(Pred::made)).forEach(p -> labels.put(p.term(), p.label()));
                if (latest != null) for (SnapStory s : latest.stories()) labels.put(s.term(), s.label());

                Map<String, List<HistRow>> byTerm = new TreeMap<>();
                for (HistRow r : hist) byTerm.computeIfAbsent(r.term(), k -> new ArrayList<>()).add(r);
                List<StoryStat> out = new ArrayList<>();
                for (var e : byTerm.entrySet()) {
                    List<HistRow> rs = e.getValue();
                    List<Pred> ps = preds.stream().filter(p -> p.term().equals(e.getKey())).toList();
                    out.add(new StoryStat(e.getKey(), labels.getOrDefault(e.getKey(), e.getKey()),
                            rs.stream().map(HistRow::date).min(Comparator.naturalOrder()).orElseThrow(),
                            rs.stream().map(HistRow::date).max(Comparator.naturalOrder()).orElseThrow(),
                            (int) rs.stream().map(HistRow::date).distinct().count(),
                            rs.stream().mapToInt(HistRow::rank).min().orElse(10), ps.size(),
                            (int) ps.stream().filter(Pred::graded).count(),
                            (int) ps.stream().filter(p -> p.outcome().equals("TRUE")).count()));
                }
                if (selected == null && latest != null) selected = latest.stories().get(0).term();
                updating = true;
                stats = out;
                model.fireTableDataChanged();
                updating = false;
                cards.show(body, stats.isEmpty() ? "empty" : "stories");
                if (stats.stream().noneMatch(s -> s.term().equals(selected)))
                    selected = stats.isEmpty() ? null : stats.get(list.convertRowIndexToModel(0)).term();
                select(selected);
            }

            /** Select a story in the list (clearing the search if it hides it) and show its history. */
            void select(String term) {
                if (term == null) return;
                selected = term;
                int m = -1;
                for (int i = 0; i < stats.size(); i++) if (stats.get(i).term().equals(term)) m = i;
                if (m < 0) return;
                if (list.convertRowIndexToView(m) < 0) search.setText("");
                int v = list.convertRowIndexToView(m);
                updating = true;
                list.getSelectionModel().setSelectionInterval(v, v);
                updating = false;
                list.scrollRectToVisible(list.getCellRect(v, 0, true));
                showDetail();
            }

            void refilter() {
                String q = search.getText().trim().toLowerCase(Locale.ROOT);
                sorter.setRowFilter(q.isEmpty() ? null : new RowFilter<>() {
                    @Override public boolean include(Entry<? extends javax.swing.table.TableModel, ? extends Integer> e) {
                        StoryStat s = stats.get(e.getIdentifier());
                        return (s.label() + " " + s.term()).toLowerCase(Locale.ROOT).contains(q);
                    }
                });
                // keep the selection highlighted if it is still listed
                int m = -1;
                for (int i = 0; i < stats.size(); i++) if (stats.get(i).term().equals(selected)) m = i;
                int v = m < 0 ? -1 : list.convertRowIndexToView(m);
                updating = true;
                if (v >= 0) list.getSelectionModel().setSelectionInterval(v, v); else list.clearSelection();
                updating = false;
            }

            void showDetail() {
                StoryStat s = stats.stream().filter(x -> x.term().equals(selected)).findFirst().orElse(null);
                if (s == null) return;
                List<Pred> ps = preds.stream().filter(p -> p.term().equals(s.term())).toList();

                JPanel p = new JPanel(new BorderLayout(0, 10));
                JPanel head = new JPanel(new BorderLayout(12, 4));
                JLabel title = new JLabel(s.label());
                title.setFont(title.getFont().deriveFont(Font.BOLD, 20f));
                title.setForeground(INK);
                head.add(title, BorderLayout.NORTH);
                String facts = s.days() == 1
                        ? String.format(Locale.ROOT, "In the top 10 on one run, %s, at rank #%d.", s.first().format(D), s.bestRank())
                        : String.format(Locale.ROOT, "In the top 10 on %d runs between %s and %s; best rank #%d.",
                        s.days(), s.first().format(D), s.last().format(D), s.bestRank());
                List<Pred> graded = ps.stream().filter(Pred::graded).toList();
                if (ps.isEmpty())
                    facts += " No predictions were made about it (only the top " + PREDICTED_STORIES + " stories get them).";
                else if (graded.isEmpty())
                    facts += String.format(Locale.ROOT, " %d prediction%s, none graded yet.", ps.size(), ps.size() == 1 ? "" : "s");
                else
                    facts += String.format(Locale.ROOT, " %d predictions, %d graded: %d came true (%.0f%%) against an "
                            + "average forecast of %.0f%%; Brier score %.3f.", ps.size(), graded.size(), s.hits(),
                            100.0 * s.hits() / graded.size(), 100 * graded.stream().mapToDouble(Pred::p).average().orElse(0),
                            brier(graded, Pred::p));
                head.add(wrapped(facts, INK), BorderLayout.CENTER);
                if (!ps.isEmpty()) {
                    JButton open = new JButton("Show its predictions");
                    open.setToolTipText("Open the Predictions tab filtered to this story");
                    open.addActionListener(e -> gui.showInLedger(s.label()));
                    JPanel bp = new JPanel(new BorderLayout());
                    bp.add(open, BorderLayout.NORTH);
                    head.add(bp, BorderLayout.EAST);
                }
                p.add(head, BorderLayout.NORTH);
                p.add(card(new StoryTimeline(s, history, ps)), BorderLayout.CENTER);
                Gui.show(detail, p);
            }
        }

        /**
         * One story over time, in three bands that share a date axis: its share of headlines, its rank (top 5
         * shaded), and the predictions made about it, one lane per type, each marked at its due date.
         */
        @SuppressWarnings("serial")
        static final class StoryTimeline extends JComponent {
            final StoryStat s;
            final Map<LocalDate, HistRow> rows = new HashMap<>();
            final List<LocalDate> runs;           // every run date in range, whether or not the story was in the top 10
            final List<Pred> preds;
            final List<String> lanes;
            final LocalDate from, to, lastRun;
            final List<Object[]> hits = new ArrayList<>(); // {x, y, tooltip}

            StoryTimeline(StoryStat s, List<HistRow> history, List<Pred> preds) {
                this.s = s;
                this.preds = preds;
                for (HistRow r : history) if (r.term().equals(s.term())) rows.put(r.date(), r);
                lastRun = history.stream().map(HistRow::date).max(Comparator.naturalOrder()).orElse(s.last());
                LocalDate start = s.first().minusDays(1);
                LocalDate end = preds.stream().map(Pred::due).max(Comparator.naturalOrder()).orElse(s.last());
                if (end.isBefore(s.last())) end = s.last();
                LocalDate endPad = end.plusDays(1);
                this.from = start;
                this.to = endPad;
                runs = history.stream().map(HistRow::date).filter(d -> !d.isBefore(start) && !d.isAfter(endPad))
                        .distinct().sorted().toList();
                lanes = preds.stream().map(Pred::key).distinct().sorted().toList();
                setPreferredSize(new Dimension(620, 520));
                setToolTipText("");
            }

            @Override public String getToolTipText(java.awt.event.MouseEvent e) {
                Object[] best = null;
                double bd = 9;
                for (Object[] h : hits) {
                    double d = Math.hypot(e.getX() - (double) h[0], e.getY() - (double) h[1]);
                    if (d < bd) { bd = d; best = h; }
                }
                return best == null ? null : (String) best[2];
            }

            static String laneLabel(String key) {
                String[] k = key.split("@");
                String what = switch (k[0]) {
                    case "TOP5" -> "Top 5";
                    case "SHARE_UP" -> "Share up";
                    case "TONE_PERSIST" -> "Tone persists";
                    case "TONE_HOLDS" -> "Tone holds";
                    default -> k[0];
                };
                return what + " · " + (k.length > 1 ? k[1] : "?") + "d";
            }

            @Override protected void paintComponent(Graphics g0) {
                Graphics2D g = smooth(g0);
                int w = getWidth(), h = getHeight();
                Font small = UIManager.getFont("Label.font").deriveFont(11f);
                Font bold = small.deriveFont(Font.BOLD, 12.5f);
                hits.clear();

                int left = 92, right = 24, top = 40, bottom = 30, gap = 44;   // band titles sit above each band
                int laneH = 24, lanesH = Math.max(1, lanes.size()) * laneH;
                int avail = h - top - bottom - lanesH - 2 * gap - 20;
                int shareH = (int) (avail * 0.6), rankH = avail - shareH;
                int x0 = left, x1 = w - right;
                int sTop = top, sBot = sTop + shareH;
                int rTop = sBot + gap, rBot = rTop + rankH;
                int lTop = rBot + gap + 20, lBot = lTop + lanesH;
                long span = Math.max(1, ChronoUnit.DAYS.between(from, to));
                java.util.function.ToDoubleFunction<LocalDate> X =
                        d -> x0 + (x1 - x0) * (double) ChronoUnit.DAYS.between(from, d) / span;

                // future (after the latest run): predictions there are still pending
                if (lastRun.isBefore(to)) {
                    int xl = (int) X.applyAsDouble(lastRun);
                    g.setColor(new Color(0xf6f7f9));
                    g.fillRect(xl, sTop - 8, x1 - xl, lBot - sTop + 8);
                    g.setColor(AXIS);
                    g.setStroke(DASHED);
                    g.drawLine(xl, sTop - 8, xl, lBot);
                    g.setStroke(new BasicStroke(1f));
                    g.setColor(MUTED);
                    g.setFont(small);
                    g.drawString("latest run", xl + 4, sTop - 12 + 10);
                }

                // ---- band 1: share of headlines
                double maxShare = rows.values().stream().mapToDouble(HistRow::share).max().orElse(0.1);
                double ymax = Math.min(1, Math.max(0.1, Math.ceil(maxShare * 1.15 / 0.1) * 0.1));
                java.util.function.DoubleUnaryOperator YS = v -> sBot - (sBot - sTop) * v / ymax;
                g.setFont(bold);
                g.setColor(INK);
                g.drawString("Share of headlines", 12, sTop - 16);
                g.setFont(small);
                g.setColor(MUTED);
                g.drawString("Dots: runs where it was in the top 10. Ticks on the axis: runs where it was not.",
                        12 + g.getFontMetrics(bold).stringWidth("Share of headlines") + 14, sTop - 16);
                double step = ymax > 0.5 ? 0.2 : 0.1;
                for (double t = 0; t <= ymax + 1e-9; t += step) {
                    int y = (int) YS.applyAsDouble(t);
                    g.setColor(GRID);
                    g.drawLine(x0, y, x1, y);
                    g.setColor(MUTED);
                    textRight(g, String.format(Locale.ROOT, "%.0f%%", t * 100), x0 - 6, y + 4);
                }
                plotSeries(g, X, d -> YS.applyAsDouble(rows.get(d).share()), sBot,
                        d -> String.format(Locale.ROOT, "%s: %.0f%% of headlines (%d of %d), rank #%d", d.format(DAY),
                                rows.get(d).share() * 100, rows.get(d).count(), rows.get(d).total(), rows.get(d).rank()));

                // ---- band 2: rank (1 at the top), top 5 shaded
                java.util.function.DoubleUnaryOperator YR = r -> rTop + (rBot - rTop) * (r - 1) / 9.0;
                g.setFont(bold);
                g.setColor(INK);
                g.drawString("Rank", 12, rTop - 16);
                g.setFont(small);
                g.setColor(new Color(0xeef3fd));
                g.fillRect(x0, (int) YR.applyAsDouble(0.5), x1 - x0, (int) (YR.applyAsDouble(5.5) - YR.applyAsDouble(0.5)));
                g.setColor(new Color(0x7a96d6));
                g.drawString("top 5", x0 + 6, (int) YR.applyAsDouble(1) + 4);
                for (int r : new int[]{1, 5, 10}) {
                    int y = (int) YR.applyAsDouble(r);
                    g.setColor(GRID);
                    g.drawLine(x0, y, x1, y);
                    g.setColor(MUTED);
                    textRight(g, "#" + r, x0 - 6, y + 4);
                }
                plotSeries(g, X, d -> YR.applyAsDouble(rows.get(d).rank()), rBot + 6,
                        d -> String.format(Locale.ROOT, "%s: rank #%d", d.format(DAY), rows.get(d).rank()));

                // ---- band 3: predictions, one lane per type, marked at the due date
                g.setFont(bold);
                g.setColor(INK);
                g.drawString("Predictions (at due date)", 8, lTop - 12);
                g.setFont(small);
                int lx = x1;
                String[][] legend = {{"void", "V"}, {"pending", "P"}, {"didn't happen", "F"}, {"came true", "T"}};
                for (String[] it : legend) {
                    int tw = g.getFontMetrics().stringWidth(it[0]);
                    lx -= tw;
                    g.setColor(MUTED);
                    g.drawString(it[0], lx, lTop - 12);
                    lx -= 14;
                    marker(g, it[1], lx + 5, lTop - 16);
                    lx -= 14;
                }
                if (lanes.isEmpty()) {
                    g.setColor(MUTED);
                    g.drawString("No predictions were made about this story.", x0, lTop + 16);
                }
                for (int i = 0; i < lanes.size(); i++) {
                    int y = lTop + i * laneH + laneH / 2;
                    g.setColor(GRID);
                    g.drawLine(x0, y, x1, y);
                    g.setColor(INK);
                    textRight(g, laneLabel(lanes.get(i)), x0 - 8, y + 4);
                    for (Pred p : preds) {
                        if (!p.key().equals(lanes.get(i))) continue;
                        double x = X.applyAsDouble(p.due());
                        String code = switch (p.outcome()) {
                            case "TRUE" -> "T";
                            case "FALSE" -> "F";
                            case "VOID" -> "V";
                            default -> "P";
                        };
                        marker(g, code, (int) x, y);
                        hits.add(new Object[]{x, (double) y, "<html><b>" + escape(statement(p)) + "</b><br>Forecast "
                                + pct(p.p()) + (Math.abs(p.p() - p.pRaw()) > 1e-9 ? " (before recalibration "
                                + pct(p.pRaw()) + ")" : "") + " · made " + p.made().format(DAY) + "<br>"
                                + outcomeText(p) + (p.graded() ? " (graded " + resolvedOn(p).format(DAY) + ")" : "")
                                + "</html>"});
                    }
                }

                // ---- shared date axis
                int every = Math.max(1, (int) Math.ceil(span / 9.0));
                DateTimeFormatter f = DateTimeFormatter.ofPattern("d MMM", Locale.UK);
                g.setFont(small);
                for (long d = 0; d <= span; d += every) {
                    LocalDate day = from.plusDays(d);
                    int x = (int) X.applyAsDouble(day);
                    g.setColor(MUTED);
                    textCentre(g, day.format(f), x, lBot + 18);
                    g.setColor(GRID);
                    g.drawLine(x, lBot + 2, x, lBot + 6);
                }
                g.dispose();
            }

            /**
             * Dots for days the story was in the top 10, joined where the runs were consecutive; a small grey tick
             * at the band's foot for runs where it was outside the top 10.
             */
            void plotSeries(Graphics2D g, java.util.function.ToDoubleFunction<LocalDate> X,
                            java.util.function.ToDoubleFunction<LocalDate> Y, int foot,
                            java.util.function.Function<LocalDate, String> tip) {
                g.setColor(CASSANDRA);
                g.setStroke(new BasicStroke(2f));
                for (int i = 1; i < runs.size(); i++) {
                    LocalDate a = runs.get(i - 1), b = runs.get(i);
                    if (rows.containsKey(a) && rows.containsKey(b))
                        g.draw(new java.awt.geom.Line2D.Double(X.applyAsDouble(a), Y.applyAsDouble(a),
                                X.applyAsDouble(b), Y.applyAsDouble(b)));
                }
                g.setStroke(new BasicStroke(1f));
                for (LocalDate d : runs) {
                    double x = X.applyAsDouble(d);
                    if (rows.containsKey(d)) {
                        double y = Y.applyAsDouble(d);
                        g.setColor(CASSANDRA);
                        g.fill(new java.awt.geom.Ellipse2D.Double(x - 3.5, y - 3.5, 7, 7));
                        hits.add(new Object[]{x, y, tip.apply(d)});
                    } else {
                        g.setColor(AXIS);
                        g.drawLine((int) x, foot - 4, (int) x, foot + 2);
                        hits.add(new Object[]{x, (double) foot, d.format(DAY) + ": not in the top 10"});
                    }
                }
            }

            /** T came true (filled green), F didn't happen (red cross), P pending (hollow), V void (grey dash). */
            static void marker(Graphics2D g, String code, int x, int y) {
                switch (code) {
                    case "T" -> {
                        g.setColor(GOOD);
                        g.fillOval(x - 5, y - 5, 10, 10);
                    }
                    case "F" -> {
                        g.setColor(BAD);
                        g.setStroke(new BasicStroke(2.2f));
                        g.drawLine(x - 4, y - 4, x + 4, y + 4);
                        g.drawLine(x - 4, y + 4, x + 4, y - 4);
                        g.setStroke(new BasicStroke(1f));
                    }
                    case "V" -> {
                        g.setColor(AXIS);
                        g.setStroke(new BasicStroke(2f));
                        g.drawLine(x - 4, y, x + 4, y);
                        g.setStroke(new BasicStroke(1f));
                    }
                    default -> {
                        g.setColor(Color.WHITE);
                        g.fillOval(x - 5, y - 5, 10, 10);
                        g.setColor(MUTED);
                        g.setStroke(new BasicStroke(1.5f));
                        g.drawOval(x - 5, y - 5, 10, 10);
                        g.setStroke(new BasicStroke(1f));
                    }
                }
            }
        }

        // ---------------------------------------------------------------- Predictions tab

        /**
         * Every prediction Cassandra has made, in a sortable, filterable, read-only table. It is built once
         * and given fresh data on each reload, so filters, sorting and scroll position survive a scheduled run.
         */
        @SuppressWarnings("serial")
        static final class Ledger extends JPanel {
            static final String[] COLS = {"Made", "Due", "Story", "Prediction", "Type", "Forecast", "Before recal.",
                    "Outcome", "Graded"};
            static final List<String> OUTCOMES = List.of("Pending", "Came true", "Didn't happen", "Void");
            static final DateTimeFormatter D = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK);

            final JFrame owner;
            List<Pred> rows = new ArrayList<>();
            final List<String> typeKeys = new ArrayList<>();   // parallel to the type box, after "All types"
            final javax.swing.table.AbstractTableModel model = new javax.swing.table.AbstractTableModel() {
                @Override public int getRowCount() { return rows.size(); }
                @Override public int getColumnCount() { return COLS.length; }
                @Override public String getColumnName(int c) { return COLS[c]; }
                @Override public Class<?> getColumnClass(int c) {
                    return switch (c) {
                        case 0, 1, 8 -> LocalDate.class;
                        case 5, 6 -> Double.class;
                        default -> String.class;
                    };
                }
                @Override public Object getValueAt(int r, int c) {
                    Pred p = rows.get(r);
                    return switch (c) {
                        case 0 -> p.made();
                        case 1 -> p.due();
                        case 2 -> p.label();
                        case 3 -> claim(p);
                        case 4 -> p.key();
                        case 5 -> p.p();
                        case 6 -> p.pRaw();
                        case 7 -> outcomeText(p);
                        default -> p.graded() || p.outcome().equals("VOID") ? resolvedOn(p) : null;
                    };
                }
            };
            final JTable table = new JTable(model) {
                @Override public String getToolTipText(java.awt.event.MouseEvent e) {
                    int r = rowAtPoint(e.getPoint());
                    return r < 0 ? null : statement(rows.get(convertRowIndexToModel(r)));
                }
            };
            final javax.swing.table.TableRowSorter<javax.swing.table.TableModel> sorter =
                    new javax.swing.table.TableRowSorter<>(model);
            final JComboBox<String> status = new JComboBox<>();
            final JComboBox<String> type = new JComboBox<>();
            final JTextField search = new JTextField(18);
            final JTextArea summary = wrapped(" ", INK);
            final java.awt.CardLayout cards = new java.awt.CardLayout();
            final JPanel body = new JPanel(cards);

            Ledger(JFrame owner) {
                this.owner = owner;
                setLayout(new BorderLayout(0, 10));
                setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

                status.addItem("All outcomes");
                OUTCOMES.forEach(status::addItem);
                type.addItem("All types");
                JButton export = new JButton("Export CSV…");
                export.addActionListener(e -> chooseAndExport());
                JButton clear = new JButton("Clear filters");
                clear.addActionListener(e -> {
                    status.setSelectedIndex(0);
                    type.setSelectedIndex(0);
                    search.setText("");
                });

                JPanel filters = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
                filters.add(new JLabel("Show:"));
                filters.add(status);
                filters.add(type);
                filters.add(new JLabel("Search:"));
                search.setToolTipText("Matches the story, the prediction or its type");
                filters.add(search);
                filters.add(clear);
                JPanel bar = new JPanel(new BorderLayout());
                bar.add(filters, BorderLayout.WEST);
                bar.add(export, BorderLayout.EAST);

                JPanel head = new JPanel(new BorderLayout(0, 8));
                head.add(bar, BorderLayout.NORTH);
                summary.setFont(summary.getFont().deriveFont(13f));
                head.add(summary, BorderLayout.CENTER);
                add(head, BorderLayout.NORTH);

                // table
                table.setRowSorter(sorter);
                table.setRowHeight(24);
                table.setShowVerticalLines(false);
                table.setGridColor(GRID);
                table.setAutoCreateRowSorter(false);
                table.getTableHeader().setReorderingAllowed(false);
                int[] widths = {92, 92, 140, 230, 120, 70, 90, 100, 92};
                for (int c = 0; c < widths.length; c++) table.getColumnModel().getColumn(c).setPreferredWidth(widths[c]);
                sorter.setComparator(7, Comparator.comparingInt((String s) -> OUTCOMES.indexOf(s)));
                sorter.setSortKeys(List.of(new RowSorter.SortKey(0, SortOrder.DESCENDING),
                        new RowSorter.SortKey(2, SortOrder.ASCENDING)));
                javax.swing.table.DefaultTableCellRenderer cell = new javax.swing.table.DefaultTableCellRenderer() {
                    @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel,
                                                                             boolean focus, int r, int c) {
                        Object shown = v instanceof LocalDate d ? d.format(D)
                                : v instanceof Double x ? String.format(Locale.ROOT, "%.0f%%", x * 100)
                                : v == null ? "" : v;
                        Component comp = super.getTableCellRendererComponent(t, shown, sel, focus, r, c);
                        setHorizontalAlignment(v instanceof Double ? SwingConstants.RIGHT : SwingConstants.LEFT);
                        setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 10));
                        if (!sel) {
                            Pred p = rows.get(t.convertRowIndexToModel(r));
                            comp.setForeground(c == 7 ? (p.outcome().equals("TRUE") ? GOOD
                                    : p.outcome().equals("FALSE") ? BAD : MUTED)
                                    : c == 6 && Math.abs(p.p() - p.pRaw()) < 1e-9 ? MUTED : INK);
                        }
                        return comp;
                    }
                };
                for (int c = 0; c < COLS.length; c++) table.getColumnModel().getColumn(c).setCellRenderer(cell);

                JScrollPane sp = new JScrollPane(table);
                sp.getViewport().setBackground(Color.WHITE);
                body.add(sp, "table");
                body.add(message("No predictions in this folder yet.",
                        "They appear here after Cassandra's first run."), "empty");
                add(body, BorderLayout.CENTER);
                add(wrapped("Hover a row for the prediction in full. Click a column heading to sort; shift-click "
                        + "to sort by a second column. \"Before recal.\" is grey where recalibration made no change. "
                        + "Export saves the rows currently shown, in the order shown.", MUTED), BorderLayout.SOUTH);

                status.addActionListener(e -> refilter());
                type.addActionListener(e -> refilter());
                search.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                    @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { refilter(); }
                    @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { refilter(); }
                    @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { refilter(); }
                });
            }

            /** New data from a reload. Filters, sort order and the chosen type are kept. */
            void setData(Collection<Pred> preds) {
                rows = new ArrayList<>(preds);
                String keepType = type.getSelectedIndex() > 0 ? typeKeys.get(type.getSelectedIndex() - 1) : null;
                List<String> keys = rows.stream().map(Pred::key).distinct().sorted().toList();
                if (!keys.equals(typeKeys)) {
                    typeKeys.clear();
                    typeKeys.addAll(keys);
                    type.removeAllItems();
                    type.addItem("All types");
                    for (String k : keys) type.addItem(typeLabel(k));
                    type.setSelectedIndex(keepType == null || !keys.contains(keepType) ? 0 : keys.indexOf(keepType) + 1);
                }
                model.fireTableDataChanged();
                cards.show(body, rows.isEmpty() ? "empty" : "table");
                refilter();
            }

            void refilter() {
                int st = status.getSelectedIndex();
                String wanted = st <= 0 ? null : OUTCOMES.get(st - 1);
                int ti = type.getSelectedIndex();
                String key = ti <= 0 || ti - 1 >= typeKeys.size() ? null : typeKeys.get(ti - 1);
                String q = search.getText().trim().toLowerCase(Locale.ROOT);
                sorter.setRowFilter(new RowFilter<>() {
                    @Override public boolean include(Entry<? extends javax.swing.table.TableModel, ? extends Integer> e) {
                        Pred p = rows.get(e.getIdentifier());
                        if (wanted != null && !outcomeText(p).equals(wanted)) return false;
                        if (key != null && !p.key().equals(key)) return false;
                        return q.isEmpty() || (p.label() + " " + p.term() + " " + claim(p) + " " + typeLabel(p.key())
                                + " " + p.key()).toLowerCase(Locale.ROOT).contains(q);
                    }
                });
                summary.setText(summarise(shown()));
            }

            /** The rows currently visible, in the order shown. */
            List<Pred> shown() {
                List<Pred> out = new ArrayList<>();
                for (int i = 0; i < table.getRowCount(); i++) out.add(rows.get(table.convertRowIndexToModel(i)));
                return out;
            }

            String summarise(List<Pred> ps) {
                if (rows.isEmpty()) return " ";
                List<Pred> graded = ps.stream().filter(Pred::graded).toList();
                String s = String.format(Locale.ROOT, "Showing %d of %d predictions.", ps.size(), rows.size());
                if (graded.isEmpty()) return s + " None of these has been graded yet.";
                long hits = graded.stream().filter(p -> p.outcome().equals("TRUE")).count();
                return s + String.format(Locale.ROOT, " Of the %d graded: %d came true (%.0f%%), against an average "
                        + "forecast of %.0f%%. Brier score %.3f (a coin flip scores 0.250).", graded.size(), hits,
                        100.0 * hits / graded.size(), 100 * graded.stream().mapToDouble(Pred::p).average().orElse(0),
                        brier(graded, Pred::p));
            }

            void chooseAndExport() {
                JFileChooser fc = new JFileChooser();
                fc.setSelectedFile(new java.io.File(System.getProperty("user.home"), "cassandra-predictions.csv"));
                if (fc.showSaveDialog(owner) != JFileChooser.APPROVE_OPTION) return;
                Path target = fc.getSelectedFile().toPath();
                if (Files.exists(target) && JOptionPane.showConfirmDialog(owner, target.getFileName()
                        + " already exists. Replace it?", "Export CSV", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION)
                    return;
                try {
                    int n = exportCsv(target, shown());
                    JOptionPane.showMessageDialog(owner, "Saved " + n + " predictions to\n" + target);
                } catch (IOException ex) {
                    JOptionPane.showMessageDialog(owner, "Couldn't save " + target + "\n" + ex.getMessage(),
                            "Export CSV", JOptionPane.ERROR_MESSAGE);
                }
            }

            /** Write predictions as CSV. Returns how many were written. */
            static int exportCsv(Path target, List<Pred> ps) throws IOException {
                return writePredictionsCsv(target, ps);
            }
        }

        // ---------------------------------------------------------------- small helpers

        static JComponent message(String head, String body) {
            JPanel p = new JPanel(new BorderLayout(0, 8));
            p.setBorder(BorderFactory.createEmptyBorder(40, 40, 40, 40));
            JLabel h = new JLabel(head);
            h.setFont(h.getFont().deriveFont(Font.BOLD, 18f));
            p.add(h, BorderLayout.NORTH);
            p.add(wrapped(body, MUTED), BorderLayout.CENTER);
            JPanel outer = new JPanel(new BorderLayout());
            outer.add(p, BorderLayout.NORTH);
            return outer;
        }

        static JTextArea wrapped(String text, Color color) {
            JTextArea t = new JTextArea(text);
            t.setLineWrap(true);
            t.setWrapStyleWord(true);
            t.setEditable(false);
            t.setFocusable(false);
            t.setOpaque(false);
            t.setForeground(color);
            t.setFont(UIManager.getFont("Label.font"));
            // a text area normally scrolls itself into view when created; this one is just a label
            ((javax.swing.text.DefaultCaret) t.getCaret()).setUpdatePolicy(javax.swing.text.DefaultCaret.NEVER_UPDATE);
            return t;
        }

        /** Wrap a page in a vertical scroll pane that opens at the top. */
        static JComponent scrollPage(JComponent page) {
            JScrollPane scroll = new JScrollPane(page, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
            scroll.setBorder(BorderFactory.createEmptyBorder());
            scroll.getVerticalScrollBar().setUnitIncrement(16);
            SwingUtilities.invokeLater(() -> scroll.getViewport().setViewPosition(new java.awt.Point(0, 0)));
            return scroll;
        }

        static JComponent card(JComponent c) {
            JPanel p = new JPanel(new BorderLayout());
            p.setBackground(Color.WHITE);
            p.setBorder(BorderFactory.createLineBorder(GRID));
            p.add(c, BorderLayout.CENTER);
            return p;
        }

        static Graphics2D smooth(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            return g2;
        }

        static final BasicStroke DASHED = new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND,
                10f, new float[]{5f, 4f}, 0f);

        static void title(Graphics2D g, String title, String subtitle, int x, int y) {
            Font base = UIManager.getFont("Label.font");
            g.setColor(INK);
            g.setFont(base.deriveFont(Font.BOLD, 14f));
            g.drawString(title, x, y);
            g.setColor(MUTED);
            g.setFont(base.deriveFont(11.5f));
            g.drawString(subtitle, x, y + 17);
        }

        static void textRight(Graphics2D g, String s, int x, int y) {
            g.drawString(s, x - g.getFontMetrics().stringWidth(s), y);
        }

        static void textCentre(Graphics2D g, String s, int x, int y) {
            g.drawString(s, x - g.getFontMetrics().stringWidth(s) / 2, y);
        }

        /** Wilson score interval for a proportion: a fair range for the true rate behind obs out of n. */
        static double[] wilson(double obs, int n, double z) {
            double z2 = z * z, d = 1 + z2 / n;
            double centre = (obs + z2 / (2 * n)) / d;
            double half = z * Math.sqrt(obs * (1 - obs) / n + z2 / (4.0 * n * n)) / d;
            return new double[]{Math.max(0, centre - half), Math.min(1, centre + half)};
        }

        // ---------------------------------------------------------------- reliability diagram

        /** Forecast probability against how often it came true, one dot per band; the diagonal is perfect. */
        @SuppressWarnings("serial")
        static final class ReliabilityChart extends JComponent {
            final Accuracy a;
            final List<double[]> hits = new ArrayList<>(); // x, y, radius, bin index (for tooltips)

            ReliabilityChart(Accuracy a) {
                this.a = a;
                setPreferredSize(new Dimension(480, 420));
                setToolTipText("");
            }

            @Override public String getToolTipText(java.awt.event.MouseEvent e) {
                for (double[] h : hits)
                    if (Math.hypot(e.getX() - h[0], e.getY() - h[1]) <= h[2] + 3) {
                        Bin b = a.bins().get((int) h[3]);
                        return String.format(Locale.ROOT, "<html><b>Forecasts of %.0f-%.0f%%</b><br>%d predictions, "
                                + "average forecast %.0f%%<br>came true %.0f%% of the time<br>%s</html>",
                                b.lo() * 100, b.hi() * 100, b.n(), b.avgForecast() * 100, b.observed() * 100, b.verdict());
                    }
                return null;
            }

            @Override protected void paintComponent(Graphics g0) {
                Graphics2D g = smooth(g0);
                int w = getWidth(), h = getHeight();
                title(g, "When she says X%, does it happen X% of the time?",
                        "Each dot is one band of forecasts. On the diagonal = perfectly calibrated.", 16, 24);

                int left = 58, right = 24, top = 64, bottom = 74;
                int size = Math.max(60, Math.min(w - left - right, h - top - bottom));
                int x0 = left + (w - left - right - size) / 2, y0 = top, x1 = x0 + size, y1 = y0 + size;
                Font small = UIManager.getFont("Label.font").deriveFont(11f);
                g.setFont(small);

                for (int t = 0; t <= 100; t += 20) {
                    int x = x0 + size * t / 100, y = y1 - size * t / 100;
                    g.setColor(GRID);
                    g.drawLine(x0, y, x1, y);
                    g.drawLine(x, y0, x, y1);
                    g.setColor(MUTED);
                    textRight(g, t + "%", x0 - 6, y + 4);
                    textCentre(g, t + "%", x, y1 + 16);
                }
                g.setColor(AXIS);
                g.setStroke(DASHED);
                g.drawLine(x0, y1, x1, y0);
                g.setStroke(new BasicStroke(1f));
                g.setColor(MUTED);
                g.drawString("happens more often than forecast", x0 + 8, y0 + 16);
                textRight(g, "happens less often than forecast", x1 - 8, y1 - 10);

                // axis titles
                textCentre(g, "Forecast probability", (x0 + x1) / 2, y1 + 34);
                Graphics2D gr = (Graphics2D) g.create();
                gr.rotate(-Math.PI / 2);
                textCentre(gr, "How often it came true", -(y0 + y1) / 2, x0 - 40);
                gr.dispose();

                // dots, joined, with a 90% range for the true rate behind each
                int maxN = a.bins().stream().mapToInt(Bin::n).max().orElse(1);
                hits.clear();
                java.awt.geom.Path2D line = new java.awt.geom.Path2D.Double();
                boolean first = true;
                for (int i = 0; i < a.bins().size(); i++) {
                    Bin b = a.bins().get(i);
                    if (b.n() == 0) continue;
                    double px = x0 + size * b.avgForecast(), py = y1 - size * b.observed();
                    if (first) line.moveTo(px, py); else line.lineTo(px, py);
                    first = false;
                }
                g.setColor(new Color(0x2563eb & 0xffffff | 0x66000000, true));
                g.setStroke(new BasicStroke(1.5f));
                g.draw(line);
                for (int i = 0; i < a.bins().size(); i++) {
                    Bin b = a.bins().get(i);
                    if (b.n() == 0) continue;
                    double px = x0 + size * b.avgForecast(), py = y1 - size * b.observed();
                    double[] ci = wilson(b.observed(), b.n(), 1.645);
                    g.setColor(CASSANDRA);
                    g.setStroke(new BasicStroke(1.5f));
                    int ylo = (int) (y1 - size * ci[0]), yhi = (int) (y1 - size * ci[1]);
                    g.drawLine((int) px, ylo, (int) px, yhi);
                    g.drawLine((int) px - 4, ylo, (int) px + 4, ylo);
                    g.drawLine((int) px - 4, yhi, (int) px + 4, yhi);
                    double r = 4 + 9 * Math.sqrt(b.n() / (double) maxN);
                    java.awt.geom.Ellipse2D dot = new java.awt.geom.Ellipse2D.Double(px - r, py - r, 2 * r, 2 * r);
                    if (b.n() >= 5) {
                        g.fill(dot);
                        g.setColor(Color.WHITE);
                        g.draw(dot);
                    } else {
                        g.setColor(Color.WHITE);
                        g.fill(dot);
                        g.setColor(CASSANDRA);
                        g.draw(dot);
                    }
                    // count label under the bar (above it if that would fall off the chart), clear of neighbours
                    g.setColor(INK);
                    int below = (int) Math.max(ylo, py + r) + 14, above = (int) Math.min(yhi, py - r) - 6;
                    textCentre(g, "n=" + b.n(), (int) px, below <= y1 - 4 ? below : above);
                    hits.add(new double[]{px, py, r, i});
                }
                g.setColor(MUTED);
                g.drawString("Dot size = number of predictions. Bars = 90% range for the true rate. "
                        + "Hollow = fewer than 5.", 16, h - 12);
                g.dispose();
            }
        }

        // ---------------------------------------------------------------- Brier over time

        /** Weekly Brier score on the comparable predictions: Cassandra, her raw guesses, and the base rate. */
        @SuppressWarnings("serial")
        static final class BrierChart extends JComponent {
            final Accuracy a;
            final List<WeekRow> weeks;
            int[] xs = new int[0];

            BrierChart(Accuracy a) {
                this.a = a;
                this.weeks = a.weeks().stream().filter(w -> w.comparable() > 0).toList();
                setPreferredSize(new Dimension(480, 420));
                setToolTipText("");
            }

            @Override public String getToolTipText(java.awt.event.MouseEvent e) {
                for (int i = 0; i < xs.length; i++)
                    if (Math.abs(e.getX() - xs[i]) < 14) {
                        WeekRow w = weeks.get(i);
                        return String.format(Locale.ROOT, "<html><b>Week of %s</b><br>%d comparable predictions<br>"
                                + "Cassandra %.3f<br>before recalibration %.3f<br>base-rate forecaster %.3f</html>",
                                w.week(), w.comparable(), w.compBrier(), w.compRaw(), w.compBase());
                    }
                return null;
            }

            @Override protected void paintComponent(Graphics g0) {
                Graphics2D g = smooth(g0);
                int w = getWidth(), h = getHeight();
                title(g, "Brier score by week (lower is better)",
                        "Only predictions both could make, so they face the same questions.", 16, 24);
                Font small = UIManager.getFont("Label.font").deriveFont(11f);
                g.setFont(small);

                // legend
                int lx = 16, ly = 62;
                lx = legend(g, lx, ly, CASSANDRA, new BasicStroke(2.5f), "Cassandra");
                lx = legend(g, lx, ly, RAW, DASHED, "before recalibration");
                lx = legend(g, lx, ly, BASE, new BasicStroke(2f), "base rate");
                legend(g, lx, ly, COIN, DASHED, "coin flip");

                if (weeks.size() < 2) {
                    g.setColor(MUTED);
                    g.drawString("Not enough weeks of comparable predictions yet to draw a trend.", 16, 110);
                    g.dispose();
                    return;
                }

                int left = 52, right = 28, top = 84, bottom = 52;
                int x0 = left, x1 = w - right, y0 = top, y1 = h - bottom;
                double max = 0.25;
                for (WeekRow r : weeks) max = Math.max(max, Math.max(r.compBrier(), Math.max(r.compRaw(), r.compBase())));
                double ymax = Math.ceil(max / 0.05) * 0.05 + 0.0001;

                for (double t = 0; t <= ymax; t += 0.05) {
                    int y = (int) (y1 - (y1 - y0) * t / ymax);
                    g.setColor(GRID);
                    g.drawLine(x0, y, x1, y);
                    g.setColor(MUTED);
                    textRight(g, String.format(Locale.ROOT, "%.2f", t), x0 - 6, y + 4);
                }
                int n = weeks.size();
                xs = new int[n];
                DateTimeFormatter fmt = DateTimeFormatter.ofPattern("d MMM", Locale.UK);
                int every = Math.max(1, (int) Math.ceil(n / 8.0));
                for (int i = 0; i < n; i++) {
                    xs[i] = x0 + 10 + (int) ((x1 - x0 - 20) * (n == 1 ? 0.5 : i / (double) (n - 1)));
                    if (i % every == 0 || i == n - 1) {
                        g.setColor(MUTED);
                        textCentre(g, weeks.get(i).week().format(fmt), xs[i], y1 + 16);
                    }
                }
                g.setColor(MUTED);
                textCentre(g, "Week starting (by date graded)", (x0 + x1) / 2, y1 + 36);

                int coinY = (int) (y1 - (y1 - y0) * 0.25 / ymax);
                g.setColor(COIN);
                g.setStroke(DASHED);
                g.drawLine(x0, coinY, x1, coinY);

                series(g, i -> weeks.get(i).compRaw(), RAW, DASHED, false, ymax, y0, y1);
                series(g, i -> weeks.get(i).compBase(), BASE, new BasicStroke(2f), true, ymax, y0, y1);
                series(g, i -> weeks.get(i).compBrier(), CASSANDRA, new BasicStroke(2.5f), true, ymax, y0, y1);
                g.dispose();
            }

            void series(Graphics2D g, java.util.function.IntToDoubleFunction v, Color c, BasicStroke s, boolean dots,
                        double ymax, int y0, int y1) {
                java.awt.geom.Path2D p = new java.awt.geom.Path2D.Double();
                for (int i = 0; i < xs.length; i++) {
                    double y = y1 - (y1 - y0) * v.applyAsDouble(i) / ymax;
                    if (i == 0) p.moveTo(xs[i], y); else p.lineTo(xs[i], y);
                }
                g.setColor(c);
                g.setStroke(s);
                g.draw(p);
                if (dots)
                    for (int i = 0; i < xs.length; i++) {
                        double y = y1 - (y1 - y0) * v.applyAsDouble(i) / ymax;
                        g.fill(new java.awt.geom.Ellipse2D.Double(xs[i] - 3.5, y - 3.5, 7, 7));
                    }
            }

            static int legend(Graphics2D g, int x, int y, Color c, BasicStroke s, String label) {
                g.setColor(c);
                g.setStroke(s);
                g.drawLine(x, y - 4, x + 22, y - 4);
                g.setStroke(new BasicStroke(1f));
                g.setColor(INK);
                g.drawString(label, x + 28, y);
                return x + 28 + g.getFontMetrics().stringWidth(label) + 18;
            }
        }

        static final String VERSION = "2.5";
        static final String REPO = REPO_URL;

        void showAbout() {
            JEditorPane text = new JEditorPane("text/html", "<html><body style='font-family: sans-serif'>"
                    + "<b>Cassandra Version " + VERSION + ".</b><br><br>"
                    + "Written by Mario Gianota.<br>"
                    + "Copyright 2026. MIT License.<br><br>"
                    + "Suggestions, feature requests and bug reports are welcome.<br>"
                    + "<a href='" + REPO + "'>" + REPO + "</a>."
                    + "</body></html>");
            text.setEditable(false);
            text.setOpaque(false);
            text.addHyperlinkListener(e -> {
                if (e.getEventType() == javax.swing.event.HyperlinkEvent.EventType.ACTIVATED) browse(REPO);
            });
            JOptionPane.showMessageDialog(frame, text, "About Cassandra", JOptionPane.INFORMATION_MESSAGE);
        }

        static void open(Path dir, boolean demo) {
            if (GraphicsEnvironment.isHeadless()) {
                System.out.println("--gui needs a display. Run it on your desktop, or use --report in a terminal.");
                return;
            }
            System.setProperty("apple.laf.useScreenMenuBar", "true"); // on a Mac, menus go in the top menu bar
            System.setProperty("apple.awt.application.name", "Cassandra");
            SwingUtilities.invokeLater(() -> {
                try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
                catch (Exception ignored) { /* keep the default look */ }
                new Gui(dir, demo).frame.setVisible(true);
            });
        }

        static JComponent section(String title, JComponent body) {
            JPanel p = new JPanel(new BorderLayout(0, 8));
            p.setBackground(Color.WHITE);
            p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(GRID),
                    BorderFactory.createEmptyBorder(12, 16, 12, 16)));
            JLabel h = new JLabel(title);
            h.setFont(h.getFont().deriveFont(Font.BOLD, 14f));
            h.setForeground(INK);
            p.add(h, BorderLayout.NORTH);
            transparent(body);
            p.add(body, BorderLayout.CENTER);
            return p;
        }

        /** Let a card's white show through its inner layout panels. */
        static void transparent(JComponent c) {
            if (c instanceof JPanel || c instanceof JRadioButton) c.setOpaque(false);
            for (Component k : c.getComponents()) if (k instanceof JComponent j && !(k instanceof JScrollPane)) transparent(j);
        }

        // ---------------------------------------------------------------- Run tab

        /** Sends text printed during a run, line by line, to a consumer (the Run tab's log). */
        static final class LineSink extends java.io.OutputStream {
            final java.util.function.Consumer<String> to;
            final java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();

            LineSink(java.util.function.Consumer<String> to) { this.to = to; }

            @Override public synchronized void write(int b) {
                if (b == '\n') flushLine(); else buf.write(b);
            }

            synchronized void flushLine() {
                to.accept(buf.toString(StandardCharsets.UTF_8));
                buf.reset();
            }
        }

        /**
         * Run Cassandra from the window: today's run on live feeds, or demo days, plus a health check of the
         * folder's run history. Runs happen in the background and print to the log here.
         */
        @SuppressWarnings("serial")
        static final class RunPanel extends JPanel {
            final Gui gui;
            final JRadioButton live = new JRadioButton("Live news");
            final JRadioButton demo = new JRadioButton("Demo headlines (offline)");
            final JTextArea modeNote = wrapped(" ", MUTED);
            final JButton runNow = new JButton("Run now");
            final JButton simulate = new JButton("Simulate");
            final JSpinner days = new JSpinner(new SpinnerNumberModel(35, 1, 120, 1));
            final JLabel daysLabel = new JLabel("days");
            final JPanel simGroup = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));   // demo mode only
            final JButton stop = new JButton("Stop");
            final JProgressBar progress = new JProgressBar();
            final JTextArea health = wrapped(" ", INK);
            final JTextArea log = new JTextArea();
            volatile boolean stopRequested;
            boolean running;
            Path dir;
            List<HistRow> history = List.of();

            RunPanel(Gui gui) {
                this.gui = gui;
                setLayout(new BorderLayout(0, 12));
                setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

                ButtonGroup g = new ButtonGroup();
                g.add(live);
                g.add(demo);
                live.addActionListener(e -> gui.setDemoMode(false));
                demo.addActionListener(e -> gui.setDemoMode(true));
                JPanel modes = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
                modes.add(new JLabel("Headlines from:"));
                modes.add(live);
                modes.add(demo);

                runNow.addActionListener(e -> start(gui.demoMode ? List.of(nextDemoDay())
                        : List.of(LocalDate.now(ZoneOffset.UTC)), true));
                simulate.addActionListener(e -> {
                    List<LocalDate> ds = new ArrayList<>();
                    LocalDate d = nextDemoDay();
                    for (int i = 0; i < (Integer) days.getValue(); i++) ds.add(d.plusDays(i));
                    start(ds, false);
                });
                stop.addActionListener(e -> {
                    stopRequested = true;
                    stop.setEnabled(false);
                    append("Stopping after the current day…");
                });
                stop.setEnabled(false);
                progress.setStringPainted(true);
                progress.setString("Idle");
                JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
                buttons.add(runNow);
                simGroup.add(simulate);
                simGroup.add(days);
                simGroup.add(daysLabel);
                buttons.add(simGroup);
                buttons.add(stop);
                modes.setOpaque(false);
                buttons.setOpaque(false);
                live.setOpaque(false);
                demo.setOpaque(false);
                JPanel controls = new JPanel(new BorderLayout(0, 8));
                controls.add(modes, BorderLayout.NORTH);
                controls.add(modeNote, BorderLayout.CENTER);
                JPanel row = new JPanel(new BorderLayout(0, 8));
                row.setOpaque(false);
                row.add(buttons, BorderLayout.NORTH);
                row.add(progress, BorderLayout.SOUTH);
                controls.add(row, BorderLayout.SOUTH);

                JPanel top = new JPanel(new GridLayout(1, 2, 12, 0));
                top.add(section("Run Cassandra", controls));
                top.add(section("Run health", health));
                add(top, BorderLayout.NORTH);

                log.setEditable(false);
                log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                log.setMargin(new Insets(8, 10, 8, 10));
                ((javax.swing.text.DefaultCaret) log.getCaret()).setUpdatePolicy(javax.swing.text.DefaultCaret.ALWAYS_UPDATE);
                JScrollPane sp = new JScrollPane(log);
                JButton clear = new JButton("Clear log");
                clear.addActionListener(e -> log.setText(""));
                JPanel logHead = new JPanel(new BorderLayout());
                JLabel lh = new JLabel("Log");
                lh.setFont(lh.getFont().deriveFont(Font.BOLD, 14f));
                logHead.add(lh, BorderLayout.WEST);
                logHead.add(clear, BorderLayout.EAST);
                JPanel logPanel = new JPanel(new BorderLayout(0, 6));
                logPanel.add(logHead, BorderLayout.NORTH);
                logPanel.add(sp, BorderLayout.CENTER);
                add(logPanel, BorderLayout.CENTER);
                updateMode();
            }

            void updateMode() {
                live.setSelected(!gui.demoMode);
                demo.setSelected(gui.demoMode);
                boolean d = gui.demoMode;
                runNow.setText(d ? "Run next demo day" : "Run now");
                simGroup.setVisible(d);
                modeNote.setText(d
                        ? "Demo mode uses synthetic headlines and its own folder ("
                        + gui.demoDir.toAbsolutePath().normalize() + "), so it never touches your real track record. "
                        + "Each run is the next day of the demo storyline."
                        : "Fetches today's headlines from your feeds (see Settings) and runs exactly as a scheduled run "
                        + "would, saving to " + gui.liveDir.toAbsolutePath().normalize() + ". Running again on the same "
                        + "day replaces that day's history; predictions already made today are kept.");
            }

            /** The day after the demo folder's latest run, or the start of the demo storyline. */
            LocalDate nextDemoDay() {
                return history.stream().map(HistRow::date).max(Comparator.naturalOrder())
                        .map(d -> d.plusDays(1)).orElse(DEMO_START);
            }

            void setData(Path dir, List<HistRow> history, Collection<Pred> preds) {
                this.dir = dir;
                this.history = history;
                updateMode();
                health.setText(healthText(history, preds));
            }

            String healthText(List<HistRow> history, Collection<Pred> preds) {
                if (history.isEmpty())
                    return "No runs recorded in this folder yet." + (gui.demoMode
                            ? " Run next demo day starts the storyline on " + DEMO_START.format(LONG_DAY) + "."
                            : " Press Run now, or set up a scheduled job (see the README).");
                TreeSet<LocalDate> runs = new TreeSet<>();
                for (HistRow r : history) runs.add(r.date());
                LocalDate last = runs.last();
                long voided = preds.stream().filter(p -> p.outcome().equals("VOID")).count();
                long settled = preds.stream().filter(p -> !p.outcome().equals("PENDING")).count();
                StringBuilder s = new StringBuilder();
                if (gui.demoMode) {
                    s.append("Latest demo day: ").append(last.format(LONG_DAY)).append(". Next run: ")
                            .append(last.plusDays(1).format(LONG_DAY)).append(".");
                } else {
                    LocalDate today = LocalDate.now(ZoneOffset.UTC);
                    long age = ChronoUnit.DAYS.between(last, today);
                    s.append("Latest run: ").append(last.format(LONG_DAY)).append(age == 0 ? " (today)."
                            : age == 1 ? " (yesterday)." : age > 1 ? " (" + age + " days ago)." : ".");
                    // missed days: from the first run to yesterday (today may not have run yet), last 30 days
                    LocalDate end = runs.contains(today) ? today : today.minusDays(1);
                    LocalDate start = runs.first().isAfter(end.minusDays(29)) ? runs.first() : end.minusDays(29);
                    List<LocalDate> missed = new ArrayList<>();
                    for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) if (!runs.contains(d)) missed.add(d);
                    if (missed.isEmpty())
                        s.append(" No missed days in the last 30.");
                    else {
                        s.append(" Missed ").append(missed.size()).append(missed.size() == 1 ? " day" : " days")
                                .append(" in the last 30: ");
                        s.append(String.join(", ", missed.stream().limit(10).map(d -> d.format(DAY)).toList()));
                        if (missed.size() > 10) s.append(" and ").append(missed.size() - 10).append(" more");
                        s.append(". Check your scheduled job.");
                    }
                }
                s.append(String.format(Locale.ROOT, "%n%nRuns recorded: %d, from %s.", runs.size(), runs.first().format(DAY)));
                int archived = archiveFiles(dir).size();
                s.append(archived == 0 ? " No archived headlines yet (runs archive them from version 2.0 on)."
                        : " Days of headlines archived for replay: " + archived + ".");
                if (settled > 0)
                    s.append(String.format(Locale.ROOT, " Predictions voided because no run graded them within %d "
                            + "days of falling due: %d of %d settled.", GRACE_DAYS, voided, settled));
                return s.toString();
            }

            void append(String line) {
                log.append(line + "\n");
            }

            void setRunning(boolean on) {
                lockControls(on);
                stop.setEnabled(on);
                gui.settingsPanel.setRunning(on);
            }

            /** Disable everything that starts a run or changes folder (also used while a replay test runs). */
            void lockControls(boolean on) {
                running = on;
                runNow.setEnabled(!on);
                simulate.setEnabled(!on);
                days.setEnabled(!on);
                live.setEnabled(!on);
                demo.setEnabled(!on);
                gui.choose.setEnabled(!on);
            }

            /**
             * Run one day per date, in the background. verbose prints the full report (as on the command line);
             * otherwise each day gets a one-line summary.
             */
            void start(List<LocalDate> dates, boolean verbose) {
                if (running) return;
                boolean isDemo = gui.demoMode;
                Path target = gui.dir;
                stopRequested = false;
                setRunning(true);
                progress.setIndeterminate(dates.size() == 1);
                progress.setMaximum(dates.size());
                progress.setValue(0);
                progress.setString(dates.size() == 1 ? "Running…" : "Day 0 of " + dates.size());
                append((isDemo ? "=== Demo " : "=== Live ") + (dates.size() == 1 ? "run for " + dates.get(0).format(LONG_DAY)
                        : dates.size() + " days from " + dates.get(0).format(DAY)) + ", saving to "
                        + target.toAbsolutePath().normalize() + " ===");

                new SwingWorker<Integer, String>() {
                    @Override protected Integer doInBackground() {
                        java.io.PrintStream original = System.out;
                        java.io.PrintStream tee = new java.io.PrintStream(new LineSink(this::publish), true,
                                StandardCharsets.UTF_8);
                        System.setOut(tee);
                        int done = 0;
                        try {
                            loadSettings(target).apply();
                            for (LocalDate d : dates) {
                                if (stopRequested) break;
                                TODAY = d;
                                NOW = isDemo ? d.atTime(12, 0).toInstant(ZoneOffset.UTC) : Instant.now();
                                FORMS.clear();   // as in a fresh run: labels come from this run's headlines only
                                List<Article> articles = isDemo ? demoArticles()
                                        : fetchAll(loadSettings(target).feeds());
                                articles = dedupe(articles);
                                if (articles.size() < MIN_ARTICLES) {
                                    System.out.println(d.format(DAY) + ": only " + articles.size() + " headlines, "
                                            + "not enough to run (needs " + MIN_ARTICLES + "). Nothing saved.");
                                } else if (verbose) {
                                    report(articles, target, true);
                                } else {
                                    RunResult r = forecastRun(articles, target, true);
                                    System.out.println(r == null ? d.format(DAY) + ": no story had enough coverage."
                                            : String.format(Locale.ROOT, "%s: %d headlines, top story \"%s\"; %d new "
                                            + "predictions, %d graded today.", d.format(DAY), r.headlines(),
                                            r.lead().label(), r.added(), r.gradedNow().size()));
                                }
                                done++;
                                setProgress(Math.min(100, 100 * done / dates.size()));
                                publish("\u0000" + done);   // progress marker for the bar
                            }
                        } catch (BusyException e) {
                            System.out.println(e.getMessage());
                        } catch (Exception e) {
                            System.out.println("The run failed: " + e);
                        } finally {
                            tee.flush();
                            System.setOut(original);
                            TODAY = LocalDate.now(ZoneOffset.UTC);
                            NOW = Instant.now();
                        }
                        return done;
                    }

                    @Override protected void process(List<String> lines) {
                        for (String l : lines) {
                            if (l.startsWith("\u0000")) {
                                int n = Integer.parseInt(l.substring(1));
                                progress.setValue(n);
                                if (dates.size() > 1) progress.setString("Day " + n + " of " + dates.size());
                            } else append(l);
                        }
                    }

                    @Override protected void done() {
                        int n;
                        try { n = get(); } catch (Exception e) { n = 0; }
                        progress.setIndeterminate(false);
                        progress.setString(n == dates.size() ? "Finished" : "Stopped after " + n + " of " + dates.size());
                        append("=== " + (n == dates.size() ? "Finished" : "Stopped") + " ===\n");
                        setRunning(false);
                        gui.reload();
                    }
                }.execute();
            }
        }

        // ---------------------------------------------------------------- Settings tab

        /**
         * Edit the data folder's cassandra.properties: the feeds and the thresholds. Unsaved edits survive the
         * automatic reload; saving takes effect from the next run, scheduled ones included.
         */
        @SuppressWarnings("serial")
        static final class SettingsPanel extends JPanel {
            final Gui gui;
            final DefaultListModel<String> feeds = new DefaultListModel<>();
            final JList<String> feedList = new JList<>(feeds);
            final JTextField newFeed = new JTextField(32);
            final JSpinner minArticles = new JSpinner(new SpinnerNumberModel(8, 3, 50, 1));
            final JSpinner predicted = new JSpinner(new SpinnerNumberModel(3, 1, 5, 1));
            final JSpinner rankPenalty = new JSpinner(new SpinnerNumberModel(0.07, 0.0, 0.2, 0.01));
            final JSpinner historyDays = new JSpinner(new SpinnerNumberModel(14, 3, 60, 1));
            final JSpinner calibration = new JSpinner(new SpinnerNumberModel(5, 2, 50, 1));
            final JSpinner grace = new JSpinner(new SpinnerNumberModel(2, 0, 7, 1));
            final JSpinner topicSlots = new JSpinner(new SpinnerNumberModel(1, 0, 5, 1));
            final JButton save = new JButton("Save");
            final JButton revert = new JButton("Revert");
            final JButton testArchive = new JButton("Test on archive…");
            final JLabel state = new JLabel(" ");
            final JTextArea where = wrapped(" ", MUTED);
            Path dir;
            boolean dirty, loading, running;

            SettingsPanel(Gui gui) {
                this.gui = gui;
                setLayout(new BorderLayout(0, 12));
                setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

                // top: where the settings live and what changing them means
                JPanel head = new JPanel(new BorderLayout(0, 6));
                JLabel h = new JLabel("Settings for this data folder");
                h.setFont(h.getFont().deriveFont(Font.BOLD, 18f));
                h.setForeground(INK);
                head.add(h, BorderLayout.NORTH);
                head.add(where, BorderLayout.CENTER);
                JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
                actions.add(save);
                actions.add(revert);
                JButton defaults = new JButton("Restore all defaults");
                actions.add(defaults);
                testArchive.setToolTipText("Replay this folder's archived headlines with the saved settings and with "
                        + "your edits, and compare how well each would have predicted");
                testArchive.addActionListener(e -> testOnArchive());
                actions.add(Box.createHorizontalStrut(8));
                actions.add(testArchive);
                actions.add(Box.createHorizontalStrut(8));
                state.setForeground(MUTED);
                actions.add(state);
                head.add(actions, BorderLayout.SOUTH);
                add(head, BorderLayout.NORTH);

                // left: feeds
                feedList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
                feedList.setVisibleRowCount(10);
                JButton add = new JButton("Add");
                JButton remove = new JButton("Remove");
                JButton test = new JButton("Test selected");
                JButton defaultFeeds = new JButton("Restore default feeds");
                add.addActionListener(e -> addFeed());
                newFeed.addActionListener(e -> addFeed());
                remove.addActionListener(e -> {
                    int[] sel = feedList.getSelectedIndices();
                    for (int i = sel.length - 1; i >= 0; i--) feeds.remove(sel[i]);
                });
                test.addActionListener(e -> testFeeds());
                defaultFeeds.addActionListener(e -> {
                    feeds.clear();
                    DEFAULT_FEEDS.forEach(feeds::addElement);
                });
                JPanel addRow = new JPanel(new BorderLayout(6, 0));
                addRow.setOpaque(false);
                addRow.add(newFeed, BorderLayout.CENTER);
                addRow.add(add, BorderLayout.EAST);
                JPanel feedButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
                feedButtons.setOpaque(false);
                feedButtons.add(remove);
                feedButtons.add(test);
                feedButtons.add(defaultFeeds);
                JPanel feedBody = new JPanel(new BorderLayout(0, 8));
                feedBody.add(wrapped("RSS 2.0 feeds Cassandra reads on live runs. Paste a feed address and press "
                        + "Add. Feeds given on the command line take priority over this list.", MUTED), BorderLayout.NORTH);
                feedBody.add(new JScrollPane(feedList), BorderLayout.CENTER);
                JPanel feedSouth = new JPanel(new BorderLayout(0, 8));
                feedSouth.setOpaque(false);
                feedSouth.add(addRow, BorderLayout.NORTH);
                feedSouth.add(feedButtons, BorderLayout.SOUTH);
                feedBody.add(feedSouth, BorderLayout.SOUTH);

                // right: thresholds
                JPanel th = new JPanel(new java.awt.GridBagLayout());
                java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
                g.anchor = java.awt.GridBagConstraints.NORTHWEST;
                g.insets = new Insets(6, 0, 6, 10);
                Object[][] rows = {
                        {"Headlines needed for a run", minArticles,
                                "A run with fewer headlines than this stops without saving anything."},
                        {"Stories that get predictions", predicted,
                                "How many of the day's leading stories get predictions (1 to 5)."},
                        {"Rank penalty", rankPenalty,
                                "How much lower the starting \"still in the top 5\" probability is for each rank below first."},
                        {"Trend look-back (days)", historyDays, "How many days of history the coverage trend is fitted over."},
                        {"Weight of first guess (results)", calibration,
                                "How many graded results her first guess is worth. After this many, a type's record counts as much as her guess."},
                        {"Grace period (days)", grace,
                                "How long after its due date a prediction can still be graded. After that it is voided."},
                        {"Slots for perennial topics", topicSlots,
                                "How many subjects that are in the news almost every day (\"ai\", \"trump\") may get predictions. The other slots go to news stories."}};
                for (int i = 0; i < rows.length; i++) {
                    g.gridy = i;
                    g.gridx = 0;
                    g.weightx = 0;
                    g.fill = java.awt.GridBagConstraints.NONE;
                    JLabel l = new JLabel((String) rows[i][0]);
                    l.setForeground(INK);
                    th.add(l, g);
                    g.gridx = 1;
                    JSpinner sp = (JSpinner) rows[i][1];
                    sp.setPreferredSize(new Dimension(72, sp.getPreferredSize().height));
                    th.add(sp, g);
                    g.gridx = 2;
                    g.weightx = 1;
                    g.fill = java.awt.GridBagConstraints.HORIZONTAL;
                    th.add(wrapped((String) rows[i][2], MUTED), g);
                }
                JPanel thBody = new JPanel(new BorderLayout(0, 8));
                thBody.add(th, BorderLayout.NORTH);
                thBody.add(wrapped("Changes apply from the next run. Past predictions are never re-scored, so changing "
                        + "these partway through means the track record mixes two set-ups.", MUTED), BorderLayout.SOUTH);

                JPanel cols = new JPanel(new GridLayout(1, 2, 12, 0));
                cols.add(section("News feeds", feedBody));
                cols.add(section("Thresholds", thBody));
                JPanel holder = new JPanel(new BorderLayout());
                holder.add(cols, BorderLayout.NORTH);
                add(holder, BorderLayout.CENTER);

                // change tracking
                feeds.addListDataListener(new javax.swing.event.ListDataListener() {
                    @Override public void intervalAdded(javax.swing.event.ListDataEvent e) { changed(); }
                    @Override public void intervalRemoved(javax.swing.event.ListDataEvent e) { changed(); }
                    @Override public void contentsChanged(javax.swing.event.ListDataEvent e) { changed(); }
                });
                for (JSpinner sp : List.of(minArticles, predicted, rankPenalty, historyDays, calibration, grace, topicSlots)) {
                    sp.addChangeListener(e -> changed());
                    if (sp == rankPenalty) sp.setEditor(new JSpinner.NumberEditor(sp, "0.00"));
                }
                save.addActionListener(e -> save());
                revert.addActionListener(e -> {
                    dirty = false;
                    fill(loadSettings(dir));
                });
                defaults.addActionListener(e -> fill(Settings.defaults(), true));
                updateState(null);
            }

            void changed() {
                if (loading) return;
                dirty = true;
                updateState(null);
            }

            void updateState(String message) {
                save.setEnabled(dirty && !running);
                revert.setEnabled(dirty);
                testArchive.setEnabled(!running && dir != null && !archiveFiles(dir).isEmpty());
                state.setText(message != null ? message : dirty ? "Unsaved changes" : " ");
                state.setForeground(dirty && message == null ? new Color(0x8a5a00) : MUTED);
            }

            void setRunning(boolean on) {
                running = on;
                updateState(null);
            }

            /** The thresholds that differ between two settings, in words ("Stories that get predictions: 3 → 2"). */
            static List<String> differences(Settings a, Settings b) {
                List<String> out = new ArrayList<>();
                if (a.minArticles() != b.minArticles())
                    out.add("Headlines needed for a run: " + a.minArticles() + " → " + b.minArticles());
                if (a.predictedStories() != b.predictedStories())
                    out.add("Stories that get predictions: " + a.predictedStories() + " → " + b.predictedStories());
                if (Math.abs(a.rankPenalty() - b.rankPenalty()) > 1e-9)
                    out.add("Rank penalty: " + plain(a.rankPenalty()) + " → " + plain(b.rankPenalty()));
                if (a.historyDays() != b.historyDays())
                    out.add("Trend look-back: " + a.historyDays() + " → " + b.historyDays() + " days");
                if (a.minForCalibration() != b.minForCalibration())
                    out.add("Weight of first guess: " + a.minForCalibration() + " → " + b.minForCalibration());
                if (a.graceDays() != b.graceDays())
                    out.add("Grace period: " + a.graceDays() + " → " + b.graceDays() + " days");
                if (a.topicSlots() != b.topicSlots())
                    out.add("Slots for perennial topics: " + a.topicSlots() + " → " + b.topicSlots());
                return out;
            }

            /**
             * Replay the folder's archive twice, in temporary folders, once with the saved settings and once with the
             * edits in the form, and show how each would have done. Nothing in the data folder changes.
             */
            void testOnArchive() {
                Settings saved = loadSettings(dir);
                Settings edited = current();
                List<String> diff = differences(saved, edited);
                if (diff.isEmpty()) {
                    JOptionPane.showMessageDialog(gui.frame, "Change one or more thresholds first. This test replays the "
                            + "archive with the saved settings and with your edits, and compares the two.\n(Feeds "
                            + "don't matter here: a replay uses the archived headlines.)", "Test on archive",
                            JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                int days = archiveFiles(dir).size();
                Path source = dir;

                JDialog wait = new JDialog(gui.frame, "Test on archive", true);
                JProgressBar bar = new JProgressBar(0, 2 * days);
                bar.setStringPainted(true);
                JButton cancel = new JButton("Cancel");
                boolean[] stop = new boolean[1];
                cancel.addActionListener(e -> { stop[0] = true; cancel.setEnabled(false); });
                JPanel wp = new JPanel(new BorderLayout(0, 10));
                wp.setBorder(BorderFactory.createEmptyBorder(16, 16, 16, 16));
                wp.add(new JLabel("Replaying " + days + " archived days twice…"), BorderLayout.NORTH);
                bar.setPreferredSize(new Dimension(380, bar.getPreferredSize().height));
                wp.add(bar, BorderLayout.CENTER);
                JPanel cp = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
                cp.add(cancel);
                wp.add(cp, BorderLayout.SOUTH);
                wait.setContentPane(wp);
                wait.pack();
                wait.setLocationRelativeTo(gui.frame);
                wait.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);

                gui.runPanel.lockControls(true);
                setRunning(true);
                new SwingWorker<Accuracy[], String>() {
                    int done;

                    @Override protected Accuracy[] doInBackground() throws Exception {
                        Path a = Files.createTempDirectory("cassandra-saved-");
                        Path b = Files.createTempDirectory("cassandra-edited-");
                        java.io.PrintStream original = System.out;
                        System.setOut(new java.io.PrintStream(java.io.OutputStream.nullOutputStream()));
                        try {
                            publish("Saved settings");
                            replay(source, a, saved, line -> publish(""), () -> stop[0]);
                            publish("Your edits");
                            replay(source, b, edited, line -> publish(""), () -> stop[0]);
                            if (stop[0]) return null;
                            return new Accuracy[]{loadAccuracy(a), loadAccuracy(b)};
                        } finally {
                            System.setOut(original);
                            saved.apply();   // a replay applies its settings; put the saved ones back
                            deleteTree(a);
                            deleteTree(b);
                        }
                    }

                    @Override protected void process(List<String> chunks) {
                        for (String c : chunks) {
                            if (c.isEmpty()) bar.setValue(++done);
                            else bar.setString(c + "…");
                        }
                    }

                    @Override protected void done() {
                        wait.dispose();
                        gui.runPanel.lockControls(false);
                        setRunning(false);
                        Accuracy[] r;
                        try { r = get(); } catch (Exception e) {
                            JOptionPane.showMessageDialog(gui.frame, "The test failed: " + e.getMessage(),
                                    "Test on archive", JOptionPane.ERROR_MESSAGE);
                            return;
                        }
                        if (r == null) return;   // cancelled
                        showComparison(days, diff, r[0], r[1]);
                    }
                }.execute();
                wait.setVisible(true);   // modal until the worker disposes it
            }

            static void deleteTree(Path p) {
                try (var s = Files.walk(p)) {
                    s.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
                } catch (IOException ignored) { /* temporary files; the system cleans them up eventually */ }
            }

            void showComparison(int days, List<String> diff, Accuracy a, Accuracy b) {
                String[] rows = {"Predictions graded", "Came true", "Average forecast", "Brier score (lower is better)",
                        "Skill vs base rate", "90% interval for skill"};
                java.util.function.Function<Accuracy, String[]> col = x -> x == null || x.graded().isEmpty()
                        ? new String[]{"0", "–", "–", "–", "–", "–"}
                        : new String[]{String.valueOf(x.graded().size()),
                        pct(x.graded().stream().mapToDouble(Cassandra::outcome).average().orElse(0)),
                        pct(x.graded().stream().mapToDouble(Pred::p).average().orElse(0)),
                        String.format(Locale.ROOT, "%.3f", x.bCass()), num(x.skill(), "%+.2f"),
                        x.ci() == null ? "too few to judge"
                                : String.format(Locale.ROOT, "%+.2f to %+.2f", x.ci()[0], x.ci()[1])};
                String[] ca = col.apply(a), cb = col.apply(b);
                StringBuilder h = new StringBuilder("<html><body style='font-family: sans-serif; width: 470px'>");
                h.append("<p>Both replays used the same <b>").append(days).append(" archived days</b>. Your edits:</p><ul>");
                for (String d : diff) h.append("<li>").append(escape(d)).append("</li>");
                h.append("</ul><table cellpadding='5' cellspacing='0'>")
                        .append("<tr><th></th><th align='right'>Saved settings</th><th align='right'>&nbsp;&nbsp;Your edits</th></tr>");
                for (int i = 0; i < rows.length; i++)
                    h.append("<tr><td>").append(rows[i]).append("</td><td align='right'>").append(ca[i])
                            .append("</td><td align='right'>&nbsp;&nbsp;<b>").append(cb[i]).append("</b></td></tr>");
                h.append("</table><p style='margin-top: 10px'>").append(escape(verdict(a, b))).append("</p>")
                        .append("<p style='margin-top: 8px; color: #6b7280'>The data folder was not changed. Save your edits to use them "
                                + "from the next run, or Revert to discard them.</p></body></html>");
                JOptionPane.showMessageDialog(gui.frame, new JLabel(h.toString()), "Test on archive: results",
                        JOptionPane.PLAIN_MESSAGE);
            }

            /** A plain reading of the comparison, which does not claim more than the intervals support. */
            static String verdict(Accuracy a, Accuracy b) {
                if (a == null || b == null || a.ci() == null || b.ci() == null)
                    return "Too few graded predictions to compare skill fairly yet. A longer archive will give a "
                            + "clearer answer.";
                double d = b.skill() - a.skill();
                boolean overlap = b.ci()[0] <= a.ci()[1] && a.ci()[0] <= b.ci()[1];
                String dir = Math.abs(d) < 0.01 ? "about the same skill as" : d > 0 ? "more skill than" : "less skill than";
                return "Your edits show " + dir + " the saved settings (" + String.format(Locale.ROOT, "%+.2f", d)
                        + " in skill). " + (overlap
                        ? "The two intervals overlap, so the difference could be luck; don't read much into it yet."
                        : "The intervals don't overlap, so the difference is probably real, at least on these days.")
                        + (a.graded().size() != b.graded().size()
                        ? " Note that the two made different numbers of predictions, so they were not tested on "
                        + "exactly the same questions." : "");
            }

            /** Fresh settings from a reload. Unsaved edits to the same folder are kept. */
            void setData(Path folder, Settings s) {
                boolean sameFolder = folder.equals(dir);
                dir = folder;
                Path f = folder.resolve(CONFIG).toAbsolutePath().normalize();
                where.setText((Files.exists(f) ? "Saved in " + f : "Using the defaults. Saving creates " + f)
                        + ". Cassandra reads this file on every run in this folder, scheduled ones included.");
                if (dirty && sameFolder) return;
                dirty = false;
                fill(s);
            }

            void fill(Settings s) { fill(s, false); }

            void fill(Settings s, boolean markDirty) {
                loading = true;
                feeds.clear();
                s.feeds().forEach(feeds::addElement);
                minArticles.setValue(s.minArticles());
                predicted.setValue(s.predictedStories());
                rankPenalty.setValue(s.rankPenalty());
                historyDays.setValue(s.historyDays());
                calibration.setValue(s.minForCalibration());
                grace.setValue(s.graceDays());
                topicSlots.setValue(s.topicSlots());
                loading = false;
                if (markDirty) dirty = true;
                updateState(null);
            }

            Settings current() {
                return new Settings(Collections.list(feeds.elements()), (Integer) minArticles.getValue(),
                        (Integer) predicted.getValue(), Math.round((Double) rankPenalty.getValue() * 100) / 100.0,
                        (Integer) historyDays.getValue(), (Integer) calibration.getValue(), (Integer) grace.getValue(),
                        (Integer) topicSlots.getValue());
            }

            void addFeed() {
                String u = newFeed.getText().trim();
                if (u.isEmpty()) return;
                if (!(u.startsWith("https://") || u.startsWith("http://"))) {
                    JOptionPane.showMessageDialog(gui.frame, "A feed address must start with https:// or http://",
                            "Add feed", JOptionPane.WARNING_MESSAGE);
                    return;
                }
                if (!feeds.contains(u)) feeds.addElement(u);
                newFeed.setText("");
            }

            void testFeeds() {
                List<String> sel = feedList.getSelectedValuesList();
                if (sel.isEmpty()) sel = Collections.list(feeds.elements());
                List<String> urls = sel;
                state.setText("Testing " + urls.size() + (urls.size() == 1 ? " feed…" : " feeds…"));
                new SwingWorker<String, Void>() {
                    @Override protected String doInBackground() {
                        StringBuilder out = new StringBuilder();
                        for (String u : urls) {
                            try {
                                out.append("✓ ").append(fetchFeed(u).size()).append(" headlines: ").append(u);
                            } catch (Exception e) {
                                out.append("✗ Could not read ").append(u).append(" (").append(e.getMessage()).append(")");
                            }
                            out.append('\n');
                        }
                        return out.toString();
                    }
                    @Override protected void done() {
                        updateState(null);
                        String text;
                        try { text = get(); } catch (Exception e) { text = e.toString(); }
                        JTextArea t = new JTextArea(text.trim());
                        t.setEditable(false);
                        JOptionPane.showMessageDialog(gui.frame, new JScrollPane(t), "Feed test",
                                JOptionPane.INFORMATION_MESSAGE);
                    }
                }.execute();
            }

            void save() {
                Settings s = current();
                if (s.feeds().isEmpty()) {
                    JOptionPane.showMessageDialog(gui.frame, "Add at least one feed before saving.", "Settings",
                            JOptionPane.WARNING_MESSAGE);
                    return;
                }
                try {
                    saveSettings(dir, s);
                    dirty = false;
                    updateState("Saved at " + java.time.LocalTime.now().withNano(0) + ". Used from the next run.");
                    setData(dir, s);
                    updateState("Saved at " + java.time.LocalTime.now().withNano(0) + ". Used from the next run.");
                } catch (IOException e) {
                    JOptionPane.showMessageDialog(gui.frame, "Couldn't save the settings: " + e.getMessage(),
                            "Settings", JOptionPane.ERROR_MESSAGE);
                }
            }
        }
    }
}
