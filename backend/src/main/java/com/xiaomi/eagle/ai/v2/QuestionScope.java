package com.xiaomi.eagle.ai.v2;

import com.xiaomi.eagle.query.QueryContext;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.time.DayOfWeek;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从中文问题里解析查询时间窗（G2 的第二个输入）。
 *
 * <p>为什么必须解析：用户问「7002 本周差评怎么样」时，请求体里往往没有 date 字段，
 * 旧实现就退到「最近 7 天」默认窗，同一 SKU 同一周在 L6 查出来是 1 条、问答却按别的窗口取数，
 * 两边数字永远对不上。这里只认问题里明确说了的时间词，说不出来才让上层用默认窗。
 *
 * <p>绝对日期也必须认：真机事故是「9601 在 2026-11-24 怎么样」，问句里有完整日期，
 * 旧实现只认相对时间 → 静默回落 7 天窗，首页同一天是 8 条、问答却是另一个数。
 * 因此 <b>绝对日期优先于相对时间</b>，解析不出来（写错、歧义、倒置）要给出明确结果，
 * 不能让上层当成「没有日期」再回落默认窗——静默回落正是两边对不上的根因。
 *
 * <p>窗口一律「完整自然日 + 闭区间」（Asia/Shanghai）：本周=本周一到昨天，最近 N 天=昨天往前 N 天，
 * 单日=那一天。不把今天算进去——今天还在写入，纳入只会让差评率抖动。
 * 左闭右开只在下游 ES 边界转换一次（见 {@code L6ProductScopePort}）。
 */
public final class QuestionScope {

    private static final Pattern LAST_DAYS =
            Pattern.compile("(?:最近|近|过去|前)\\s*(\\d{1,3})\\s*(?:天|日)");
    private static final Pattern LAST_WEEKS =
            Pattern.compile("(?:最近|近|过去)\\s*(\\d{1,2})\\s*(?:周|星期|个周)");

    /** 日期段分隔符：~ ～ 至 到 — – 以及一个半角 -（两侧必须是完整日期，避免吃掉 ISO 里的 -）。 */
    private static final String SEP = "[~～至到—–]";

    /** ISO 日期段 2026-11-20~2026-11-24 / 2026-11-20 至 2026-11-24。 */
    private static final Pattern ISO_RANGE = Pattern.compile(
            "(\\d{4})-(\\d{1,2})-(\\d{1,2})\\s*" + SEP + "\\s*(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    /** ISO 单日 2026-11-24。 */
    private static final Pattern ISO_DAY = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    /** 斜杠日期 2026/11/24，单日或区间。 */
    private static final Pattern SLASH_RANGE = Pattern.compile(
            "(\\d{4})/(\\d{1,2})/(\\d{1,2})\\s*" + SEP + "\\s*(\\d{4})/(\\d{1,2})/(\\d{1,2})");
    private static final Pattern SLASH_DAY = Pattern.compile("(\\d{4})/(\\d{1,2})/(\\d{1,2})");
    /** 中文全日期段：2026年11月20日至2026年11月24日；终点年份可省略。 */
    private static final Pattern CN_RANGE = Pattern.compile(
            "(\\d{4})年(\\d{1,2})月(\\d{1,2})[日号]?\\s*" + SEP + "\\s*(?:(\\d{4})年)?(\\d{1,2})月(\\d{1,2})[日号]?");
    /** 中文全日期：2026年11月24日。 */
    private static final Pattern CN_DAY = Pattern.compile("(\\d{4})年(\\d{1,2})月(\\d{1,2})[日号]");
    /** 缺年份的中文日期：11月24日 —— 可能是今年也可能是去年，属于歧义，必须反问。 */
    private static final Pattern CN_MONTH_DAY = Pattern.compile("(\\d{1,2})月(\\d{1,2})[日号]");

    private QuestionScope() {
    }

    /** 解析结论。{@code NONE} 表示问题里没有任何时间信息，由上层用默认窗。 */
    public enum Status {
        NONE,
        OK,
        /** 日期写错（2 月 30 日、13 月、倒置）——必须报错，不能回落默认窗。 */
        INVALID,
        /** 缺年份等无法唯一确定的范围——必须补参。 */
        AMBIGUOUS
    }

    /**
     * 解析结果：状态 + 窗口 + 给用户看的原因。
     *
     * <p>{@code absolute} 区分「问句里写的具体日期」和「本周/最近 N 天」：
     * 只有绝对日期才和页面锁定范围做冲突检查（相对时间本来就是相对今天算的，
     * 和页面日期不一致是正常的，不该拦用户）。
     */
    public record Result(Status status, Window window, String message, boolean absolute) {

        public Result {
            status = status == null ? Status.NONE : status;
            message = message == null ? "" : message;
        }

        public Result(Status status, Window window, String message) {
            this(status, window, message, false);
        }

        public static Result none() {
            return new Result(Status.NONE, null, "", false);
        }

        public static Result ok(Window window) {
            return new Result(Status.OK, window, "", false);
        }

        public static Result okAbsolute(Window window) {
            return new Result(Status.OK, window, "", true);
        }

        public static Result invalid(String message) {
            return new Result(Status.INVALID, null, message, false);
        }

        public static Result ambiguous(String message) {
            return new Result(Status.AMBIGUOUS, null, message, false);
        }

        public boolean resolved() {
            return status == Status.OK && window != null;
        }
    }

    /** 解析出的时间窗（闭区间，Asia/Shanghai 自然日）。 */
    public record Window(LocalDate start, LocalDate end) {

        public Window {
            if (start == null || end == null) {
                throw new IllegalArgumentException("时间窗不能为空");
            }
            if (start.isAfter(end)) {
                throw new IllegalArgumentException("开始日期不能晚于结束日期");
            }
        }

        public long days() {
            return java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
        }
    }

    /**
     * 完整解析：绝对日期 → 相对时间 → 无。
     *
     * <p>顺序不可换：问句里的「2026-11-24」比「最近」更明确，先认它，
     * 否则「最近一周里 2026-11-24 那天怎么样」会被算成整周。
     */
    public static Result parse(String question, LocalDate today) {
        if (question == null || question.isBlank()) {
            return Result.none();
        }
        LocalDate day = today == null ? LocalDate.now(QueryContext.ZONE) : today;
        String text = question.replaceAll("\\s+", "");

        Result absolute = absolute(text);
        if (absolute.status() != Status.NONE) {
            return absolute;
        }
        Optional<Window> relative = relative(text, day);
        return relative.map(Result::ok).orElseGet(Result::none);
    }

    /** 兼容旧调用：只有「成功」与「没有」两种；写错/歧义直接抛，交给上层给明确错误。 */
    public static Optional<Window> windowIn(String question, LocalDate today) {
        Result result = parse(question, today);
        return switch (result.status()) {
            case OK -> Optional.of(result.window());
            case INVALID -> throw new IllegalArgumentException(result.message());
            case AMBIGUOUS -> throw new IllegalArgumentException(result.message());
            case NONE -> Optional.empty();
        };
    }

    // ------------------------------------------------------------------ 绝对日期

    private static Result absolute(String text) {
        Matcher isoRange = ISO_RANGE.matcher(text);
        if (isoRange.find()) {
            return range(isoRange.group(1), isoRange.group(2), isoRange.group(3),
                    isoRange.group(4), isoRange.group(5), isoRange.group(6), "ISO 日期段");
        }
        Matcher slashRange = SLASH_RANGE.matcher(text);
        if (slashRange.find()) {
            return range(slashRange.group(1), slashRange.group(2), slashRange.group(3),
                    slashRange.group(4), slashRange.group(5), slashRange.group(6), "日期段");
        }
        Matcher cnRange = CN_RANGE.matcher(text);
        if (cnRange.find()) {
            String endYear = cnRange.group(4) == null ? cnRange.group(1) : cnRange.group(4);
            return range(cnRange.group(1), cnRange.group(2), cnRange.group(3),
                    endYear, cnRange.group(5), cnRange.group(6), "中文日期段");
        }
        Matcher isoDay = ISO_DAY.matcher(text);
        if (isoDay.find()) {
            return single(isoDay.group(1), isoDay.group(2), isoDay.group(3), "ISO 日期");
        }
        Matcher slashDay = SLASH_DAY.matcher(text);
        if (slashDay.find()) {
            return single(slashDay.group(1), slashDay.group(2), slashDay.group(3), "日期");
        }
        Matcher cnDay = CN_DAY.matcher(text);
        if (cnDay.find()) {
            return single(cnDay.group(1), cnDay.group(2), cnDay.group(3), "中文日期");
        }
        Matcher monthDay = CN_MONTH_DAY.matcher(text);
        if (monthDay.find()) {
            // 「11月24日」没说年份：今年/去年都能解释，猜一个就等于把范围改掉
            return Result.ambiguous("问题里的日期「" + monthDay.group() + "」缺少年份，请补充完整日期（如 2026-11-24）");
        }
        return Result.none();
    }

    private static Result range(String y1, String m1, String d1, String y2, String m2, String d2, String label) {
        try {
            LocalDate start = LocalDate.of(Integer.parseInt(y1), Integer.parseInt(m1), Integer.parseInt(d1));
            LocalDate end = LocalDate.of(Integer.parseInt(y2), Integer.parseInt(m2), Integer.parseInt(d2));
            if (start.isAfter(end)) {
                return Result.invalid("问题里的" + label + "起始日期晚于结束日期：" + start + " ~ " + end);
            }
            return Result.okAbsolute(new Window(start, end));
        } catch (DateTimeException e) {
            return Result.invalid("问题里的" + label + "不是有效日期：" + e.getLocalizedMessage());
        }
    }

    private static Result single(String y, String m, String d, String label) {
        try {
            LocalDate date = LocalDate.of(Integer.parseInt(y), Integer.parseInt(m), Integer.parseInt(d));
            return Result.okAbsolute(new Window(date, date));
        } catch (DateTimeException e) {
            return Result.invalid("问题里的" + label + "不是有效日期：" + e.getLocalizedMessage());
        }
    }

    // ------------------------------------------------------------------ 相对时间

    private static Optional<Window> relative(String text, LocalDate day) {
        LocalDate yesterday = day.minusDays(1);
        if (text.contains("前天")) {
            LocalDate target = day.minusDays(2);
            return Optional.of(new Window(target, target));
        }
        if (text.contains("昨天") || text.contains("昨日")) {
            return Optional.of(new Window(yesterday, yesterday));
        }
        if (text.contains("今天") || text.contains("今日")) {
            return Optional.of(new Window(day, day));
        }
        if (text.contains("上周") || text.contains("上个星期") || text.contains("上星期")) {
            LocalDate monday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
            return Optional.of(new Window(monday, monday.plusDays(6)));
        }
        if (text.contains("本周") || text.contains("这周") || text.contains("本星期")
                || text.contains("这个星期")) {
            LocalDate monday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            return Optional.of(new Window(monday, max(monday, yesterday)));
        }
        if (text.contains("本月") || text.contains("这个月")) {
            LocalDate first = day.withDayOfMonth(1);
            return Optional.of(new Window(first, max(first, yesterday)));
        }
        if (text.contains("上月") || text.contains("上个月")) {
            LocalDate lastMonthEnd = day.withDayOfMonth(1).minusDays(1);
            return Optional.of(new Window(lastMonthEnd.withDayOfMonth(1), lastMonthEnd));
        }
        Matcher weeks = LAST_WEEKS.matcher(text);
        if (weeks.find()) {
            int n = clampDays(Integer.parseInt(weeks.group(1)) * 7);
            return Optional.of(new Window(yesterday.minusDays(n - 1L), yesterday));
        }
        Matcher days = LAST_DAYS.matcher(text);
        if (days.find()) {
            int n = clampDays(Integer.parseInt(days.group(1)));
            return Optional.of(new Window(yesterday.minusDays(n - 1L), yesterday));
        }
        return Optional.empty();
    }

    private static int clampDays(int value) {
        if (value < 1) {
            return 1;
        }
        // 上限与 QueryProperties.maxRangeDays 默认值一致，避免解析出一个必被拒的窗口
        return Math.min(value, 92);
    }

    private static LocalDate max(LocalDate a, LocalDate b) {
        return a.isAfter(b) ? a : b;
    }
}
