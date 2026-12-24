package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.application.BankStatementParser.Parsed;
import com.inventoryerp.accounting.application.BankStatementParser.ParsedLine;
import com.inventoryerp.shared.web.ApiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.NumberToTextConverter;

/**
 * Statement tables (CSV text and Excel sheets) into signed lines. The heading row names the columns; what it does not
 * settle (day or month first, decimal comma or point) is settled for the whole file, never row by row, and a guess is
 * said in a warning. When the file carries a running balance, every row is checked against it.
 */
final class BankStatementTable {

    private static final Set<String> DATES = Set.of("date", "posted", "posted date", "posting date", "transaction date",
            "txn date", "trans date", "tran date", "trn date", "transaction date time", "transaction date and time",
            "transaction time", "date time", "date and time", "completion time", "completed time", "completed at", "book date",
            "booking date", "entry date", "process date", "processing date", "operation date");
    private static final Set<String> VALUE_DATES = Set.of("value date", "val date", "effective date");
    private static final Set<String> TEXTS = Set.of("description", "transaction description", "narrative", "narration",
            "transaction narration", "narrations", "details", "transaction details", "particulars",
            "transaction particulars", "memo", "remarks", "remark", "reason");
    private static final Set<String> REFERENCES = Set.of("reference", "ref", "ref no", "ref number", "reference no",
            "reference number", "reference id", "payment reference", "bank reference", "transaction id", "txn id", "tran id",
            "transaction no", "transaction number", "transaction ref", "transaction ref no", "transaction reference",
            "transaction reference no", "transaction reference number", "trans ref", "tran ref", "financial transaction id",
            "receipt no", "receipt number", "receipt", "document no", "document number", "instrument no", "instrument id",
            "cheque number", "cheque no", "chq no", "check number", "id");
    private static final Set<String> AMOUNTS = Set.of("amount", "transaction amount", "txn amount", "tran amount", "value");
    private static final Set<String> DEBITS = Set.of("debit", "debits", "debit amount", "debit amt", "dr amount", "dr amt",
            "withdrawal", "withdrawals", "withdrawal amount", "withdrawal amt", "withdrawn", "paid out", "money out", "dr");
    private static final Set<String> CREDITS = Set.of("credit", "credits", "credit amount", "credit amt", "cr amount",
            "cr amt", "deposit", "deposits", "deposit amount", "deposit amt", "lodgement", "lodgements", "paid in",
            "money in", "cr");
    /** A column saying whether the (unsigned) amount beside it is a debit or a credit. */
    private static final Set<String> SIDES = Set.of("dr cr", "cr dr", "d c", "c d", "debit credit", "credit debit",
            "debit credit indicator", "credit debit indicator", "indicator", "type", "transaction type");
    private static final Set<String> BALANCES = Set.of("balance", "running balance", "runningbalance", "closing balance",
            "book balance", "ledger balance", "account balance", "balance after");
    private static final Set<String> CURRENCIES = Set.of("currency", "ccy", "currency code", "account currency");
    private static final Set<String> STATES = Set.of("status", "transaction status", "state");

    private static final Set<String> DEBIT_MARKS = Set.of("d", "dr", "debit", "withdrawal", "paid out", "money out");
    private static final Set<String> CREDIT_MARKS = Set.of("c", "cr", "credit", "deposit", "paid in", "money in");
    /** States of a transaction that never moved money. */
    private static final Set<String> DEAD = Set.of("failed", "declined", "cancelled", "canceled", "rejected", "pending",
            "expired");

    private static final Pattern YMD = Pattern.compile("^(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})(?!\\d).*");
    private static final Pattern COMPACT = Pattern.compile("^((?:19|20)\\d{2})(\\d{2})(\\d{2})(?!\\d).*");
    private static final Pattern NUMERIC = Pattern.compile("^(\\d{1,2})[-/.](\\d{1,2})[-/.](\\d{4}|\\d{2})(?!\\d).*");
    private static final Pattern DAY_NAME = Pattern.compile("^(\\d{1,2})[-/. ]?([A-Za-z]{3,9})[-/., ]*(\\d{4}|\\d{2})(?!\\d).*");
    private static final Pattern NAME_DAY = Pattern.compile("^([A-Za-z]{3,9})[. ]+(\\d{1,2}),? +(\\d{4})(?!\\d).*");
    private static final Pattern WEEKDAY = Pattern.compile("^(?:mon|tue|wed|thu|fri|sat|sun)[a-z]*[,. ]+",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> MONTHS = List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep",
            "oct", "nov", "dec");

    private static final Pattern SIDE_SUFFIX = Pattern.compile("^(.*\\d[)]?)\\s*(DR|CR)\\.?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIGURE = Pattern.compile(
            "^((?:[^0-9.,]|(?<=[A-Za-z])\\.)*)([0-9][0-9., '’]*|[.,][0-9]+)([^0-9.,]*)$");

    private static final int HEADER_WITHIN = 60;

    /** The columns by meaning; a meaning may have several, best first. */
    private record Columns(int header, Map<String, List<Integer>> of, Set<String> currencies) {

        boolean has(String key) {
            return of.containsKey(key);
        }

        String cell(List<String> row, String key) {
            for (int i : of.getOrDefault(key, List.of())) {
                String v = i < row.size() ? row.get(i).trim() : "";
                if (!v.isEmpty()) {
                    return v;
                }
            }
            return "";
        }
    }

    /** One row's movement and the balance the bank shows after it; a null amount breaks the chain. */
    private record Step(int row, BigDecimal amount, BigDecimal balance) {}

    private BankStatementTable() {}

    // ------------------------------------------------------------------ sources

    static Parsed csv(String text) {
        List<List<String>> best = null;
        Columns columns = null;
        for (char delimiter : new char[] {',', ';', '\t', '|'}) {
            List<List<String>> rows = records(text, delimiter);
            Columns found = rows == null ? null : header(rows);
            if (found != null && (columns == null || found.of().size() > columns.of().size())) {
                best = rows;
                columns = found;
            }
        }
        if (columns == null) {
            throw noHeader();
        }
        return read(best, columns, BankStatementParser.CSV);
    }

    static Parsed excel(byte[] content) {
        try (Workbook book = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            for (Sheet sheet : book) {
                List<List<String>> rows = rows(sheet);
                Columns columns = header(rows);
                if (columns != null) {
                    return read(rows, columns, BankStatementParser.EXCEL);
                }
            }
        } catch (EncryptedDocumentException e) {
            throw ApiException.badRequest("The Excel file is protected by a password. Save it without one and import it again.");
        } catch (IOException | IllegalArgumentException | IllegalStateException | IndexOutOfBoundsException
                | org.apache.poi.ooxml.POIXMLException | org.apache.poi.util.RecordFormatException e) {
            throw ApiException.badRequest("The Excel file cannot be read. Open it and save it again as .xlsx or CSV.");
        }
        throw noHeader();
    }

    private static ApiException noHeader() {
        return ApiException.badRequest("No header row with a date and an amount column was found");
    }

    private static List<List<String>> rows(Sheet sheet) {
        if (sheet.getLastRowNum() > 200_000) {
            throw ApiException.badRequest("The Excel sheet is too large for a statement");
        }
        List<List<String>> out = new ArrayList<>();
        for (int r = 0; r <= sheet.getLastRowNum(); r++) {
            List<String> cells = new ArrayList<>();
            Row row = sheet.getRow(r);
            for (int c = 0; row != null && c < Math.min(row.getLastCellNum(), 200); c++) {
                cells.add(text(row.getCell(c)));
            }
            out.add(cells);
        }
        return out;
    }

    private static String text(Cell cell) {
        if (cell == null) {
            return "";
        }
        CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
        return switch (type) {
            case NUMERIC -> DateUtil.isCellDateFormatted(cell) ? cell.getLocalDateTimeCellValue().toLocalDate().toString()
                    // the figure as Excel shows it (15 digits), not its binary tail
                    : new BigDecimal(NumberToTextConverter.toText(cell.getNumericCellValue())).toPlainString();
            case STRING -> cell.getStringCellValue();
            default -> "";
        };
    }

    /**
     * RFC 4180 records: quotes, doubled quotes, delimiters and line breaks inside quotes. A quote in the middle of a cell
     * is text. {@code null} when a quoted cell never ends, which would swallow the rest of the file.
     */
    private static List<List<String>> records(String text, char delimiter) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"' && cell.toString().isBlank()) {
                cell.setLength(0);
                quoted = true;
            } else if (c == delimiter) {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (c == '\n') {
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                cell.append(c);
            }
        }
        if (quoted) {
            return null;
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows;
    }

    // ------------------------------------------------------------------ heading

    private static Columns header(List<List<String>> rows) {
        for (int i = 0; i < rows.size() && i < HEADER_WITHIN; i++) {
            Columns c = columns(rows.get(i), i);
            if (c.has("date") && (c.has("amount") || c.has("debit") || c.has("credit"))) {
                return c;
            }
        }
        return null;
    }

    private static Columns columns(List<String> row, int index) {
        Map<String, List<Integer>> of = new HashMap<>();
        Set<String> currencies = new TreeSet<>();
        List<Integer> valueDates = new ArrayList<>();
        for (int i = 0; i < row.size(); i++) {
            String raw = row.get(i).replaceAll("[^A-Za-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
            // "Amount (EUR)", "Debit UGX": the currency is not part of the name
            int cut = raw.lastIndexOf(' ');
            String code = cut > 0 ? currency(raw.substring(cut + 1)) : null;
            String h = (code == null ? raw : raw.substring(0, cut)).toLowerCase(Locale.ROOT);
            if (VALUE_DATES.contains(h)) {
                valueDates.add(i);
                continue;
            }
            String key = DATES.contains(h) ? "date" : TEXTS.contains(h) ? "text" : REFERENCES.contains(h) ? "reference"
                    : AMOUNTS.contains(h) ? "amount" : DEBITS.contains(h) ? "debit" : CREDITS.contains(h) ? "credit"
                    : SIDES.contains(h) ? "side" : BALANCES.contains(h) ? "balance" : CURRENCIES.contains(h) ? "currency"
                    : STATES.contains(h) ? "state" : null;
            if (key == null) {
                continue;
            }
            of.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
            if (code != null && Set.of("amount", "debit", "credit").contains(key)) {
                currencies.add(code);
            }
        }
        if (!valueDates.isEmpty()) {
            // the bank's booking date stands before its value date, wherever the columns are
            of.computeIfAbsent("date", k -> new ArrayList<>()).addAll(valueDates);
        }
        return new Columns(index, of, currencies);
    }

    /** The ISO 4217 code, or null; upper case only, so that "all" and "top" stay words. */
    private static String currency(String word) {
        if (!word.matches("[A-Z]{3}")) {
            return null;
        }
        try {
            return Currency.getInstance(word).getCurrencyCode();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ rows

    private static Parsed read(List<List<String>> rows, Columns c, String format) {
        List<String> warnings = new ArrayList<>();
        List<List<String>> body = rows.subList(c.header() + 1, rows.size());
        boolean monthFirst = monthFirst(body, c, warnings);
        boolean commaDecimal = commaDecimal(body, c, warnings);
        Set<String> currencies = new TreeSet<>(c.currencies());
        List<ParsedLine> lines = new ArrayList<>();
        List<Step> steps = new ArrayList<>();
        for (int i = c.header() + 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            String where = "Row " + (i + 1) + " skipped: ";
            String rawDate = c.cell(row, "date");
            BigDecimal balance = amount(c.cell(row, "balance"), commaDecimal);
            BigDecimal amount = rowAmount(row, c, commaDecimal);
            LocalDate date = date(rawDate, monthFirst);
            String text = c.cell(row, "text");
            if (date == null) {
                if (!rawDate.isEmpty() && !columns(row, i).has("date")) {
                    warnings.add(where + "no date in \"" + rawDate + "\"");
                } else if (rawDate.isEmpty() && amount != null) {
                    warnings.add(where + "an amount without a date");
                }
                continue;
            }
            String state = c.cell(row, "state").toLowerCase(Locale.ROOT);
            if (DEAD.contains(state)) {
                warnings.add(where + "the transaction is " + state);
                steps.add(new Step(i + 1, null, null));
                continue;
            }
            if (bothSides(row, c, commaDecimal)) {
                warnings.add(where + "both a debit and a credit");
                steps.add(new Step(i + 1, null, null));
                continue;
            }
            if (amount == null || amount.signum() == 0) {
                // an opening or closing balance row, or an information line: nothing moved
                if (amount == null && (balance == null || !unread(row, c).isEmpty())) {
                    warnings.add(where + "no amount" + unread(row, c));
                }
                steps.add(new Step(i + 1, amount == null && !unread(row, c).isEmpty() ? null : BigDecimal.ZERO, balance));
                continue;
            }
            String code = currency(c.cell(row, "currency").toUpperCase(Locale.ROOT));
            if (code != null) {
                currencies.add(code);
            }
            String reference = c.cell(row, "reference");
            lines.add(new ParsedLine(date, reference.isEmpty() ? null : reference, text.isEmpty() ? "-" : text, amount));
            steps.add(new Step(i + 1, amount, balance));
        }
        checkBalances(steps, warnings);
        if (!c.has("debit") && !c.has("credit") && c.has("side") && !lines.isEmpty()
                && lines.stream().noneMatch(l -> l.amount().signum() < 0)) {
            warnings.add("Every line is read as money in. Check the preview: the file may mark money out in a way that is"
                    + " not recognised.");
        }
        return new Parsed(format, lines, warnings, currencies, Set.of());
    }

    /** What stands in the amount cells of a row that gave no amount, for its warning. */
    private static String unread(List<String> row, Columns c) {
        String raw = List.of("amount", "debit", "credit").stream().map(k -> c.cell(row, k)).filter(v -> v.matches(".*\\d.*"))
                .collect(Collectors.joining(" / "));
        return raw.isEmpty() ? "" : " in \"" + raw + "\"";
    }

    private static boolean bothSides(List<String> row, Columns c, boolean commaDecimal) {
        BigDecimal debit = amount(c.cell(row, "debit"), commaDecimal);
        BigDecimal credit = amount(c.cell(row, "credit"), commaDecimal);
        return debit != null && credit != null && debit.signum() != 0 && credit.signum() != 0;
    }

    private static BigDecimal rowAmount(List<String> row, Columns c, boolean commaDecimal) {
        if (c.has("debit") && c.has("credit") || !c.has("amount")) {
            BigDecimal credit = amount(c.cell(row, "credit"), commaDecimal);
            if (credit != null && credit.signum() != 0) {
                return credit.abs();
            }
            BigDecimal debit = amount(c.cell(row, "debit"), commaDecimal);
            return debit == null ? credit : debit.abs().negate();
        }
        BigDecimal value = amount(c.cell(row, "amount"), commaDecimal);
        // an unsigned amount beside a DR / CR column takes its sign from it; any other word there says nothing
        String side = c.cell(row, "side").toLowerCase(Locale.ROOT).replace(".", "").trim();
        return value == null ? null : DEBIT_MARKS.contains(side) ? value.abs().negate()
                : CREDIT_MARKS.contains(side) ? value.abs() : value;
    }

    /** Oldest first or newest first: the order that fits better is taken, and what still does not fit is reported. */
    private static void checkBalances(List<Step> steps, List<String> warnings) {
        List<Integer> up = new ArrayList<>();
        List<Integer> down = new ArrayList<>();
        for (int i = 1; i < steps.size(); i++) {
            Step a = steps.get(i - 1);
            Step b = steps.get(i);
            if (a.balance() == null || b.balance() == null || a.amount() == null || b.amount() == null) {
                continue;
            }
            if (a.balance().add(b.amount()).compareTo(b.balance()) != 0) {
                up.add(b.row());
            }
            if (b.balance().add(a.amount()).compareTo(a.balance()) != 0) {
                down.add(b.row());
            }
        }
        List<Integer> off = up.size() <= down.size() ? up : down;
        if (!off.isEmpty()) {
            warnings.add("The running balance in the file does not follow from the amounts at " + off.size()
                    + " row(s), first at row " + off.getFirst() + ". Check the signs and that no row is missing.");
        }
    }

    // ------------------------------------------------------------------ dates

    /** Whether 05/03 is 3 May in this file: decided by a date that can only be read one way, else day first. */
    private static boolean monthFirst(List<List<String>> body, Columns c, List<String> warnings) {
        String dayFirst = null;
        String monthFirst = null;
        String open = null;
        for (List<String> row : body) {
            String v = c.cell(row, "date");
            Matcher m = NUMERIC.matcher(WEEKDAY.matcher(v).replaceFirst(""));
            if (!m.matches()) {
                continue;
            }
            int a = Integer.parseInt(m.group(1));
            int b = Integer.parseInt(m.group(2));
            if (a > 12 && b <= 12) {
                dayFirst = dayFirst == null ? v : dayFirst;
            } else if (b > 12 && a <= 12) {
                monthFirst = monthFirst == null ? v : monthFirst;
            } else if (a != b && a <= 12) {
                open = open == null ? v : open;
            }
        }
        if (dayFirst != null && monthFirst != null) {
            throw ApiException.badRequest("The dates in the file are mixed: " + dayFirst + " has the day first and "
                    + monthFirst + " the month first. Export the statement again with one date format.");
        }
        if (dayFirst == null && monthFirst == null && open != null) {
            warnings.add("Dates such as " + open + " are read with the day first. Check them in the preview.");
        }
        return monthFirst != null;
    }

    static LocalDate date(String raw, boolean monthFirst) {
        String v = WEEKDAY.matcher(raw.trim()).replaceFirst("");
        Matcher m = YMD.matcher(v);
        if (m.matches() || (m = COMPACT.matcher(v)).matches()) {
            return day(m.group(1), m.group(2), m.group(3));
        }
        m = NUMERIC.matcher(v);
        if (m.matches()) {
            return monthFirst ? day(m.group(3), m.group(1), m.group(2)) : day(m.group(3), m.group(2), m.group(1));
        }
        m = DAY_NAME.matcher(v);
        if (m.matches()) {
            return day(m.group(3), month(m.group(2)), m.group(1));
        }
        m = NAME_DAY.matcher(v);
        return m.matches() ? day(m.group(3), month(m.group(1)), m.group(2)) : null;
    }

    private static String month(String name) {
        return String.valueOf(MONTHS.indexOf(name.substring(0, 3).toLowerCase(Locale.ROOT)) + 1);
    }

    private static LocalDate day(String year, String month, String day) {
        try {
            int y = Integer.parseInt(year);
            return LocalDate.of(year.length() == 2 ? 2000 + y : y, Integer.parseInt(month), Integer.parseInt(day));
        } catch (DateTimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ amounts

    /** Whether the file writes a decimal comma, so that 120.000 in it is a hundred and twenty thousand. */
    private static boolean commaDecimal(List<List<String>> body, Columns c, List<String> warnings) {
        boolean comma = false;
        boolean point = false;
        String thousandths = null;
        for (List<String> row : body) {
            for (String key : List.of("amount", "debit", "credit", "balance")) {
                String v = c.cell(row, key).replaceAll("[^0-9.,]+$", "");
                comma |= v.matches(".*\\d,\\d{1,2}");
                point |= v.matches(".*\\d\\.\\d{1,2}") || v.matches(".*,\\d{3}\\.\\d+");
                if (thousandths == null && v.matches("[^.,]*[1-9]\\d{0,2}\\.\\d{3}")) {
                    thousandths = v;
                }
            }
        }
        if (thousandths != null && !comma && !point) {
            warnings.add("Amounts such as " + thousandths + " are read with a decimal point, not as thousands. Check them in"
                    + " the preview.");
        }
        return comma && !point;
    }

    /**
     * {@code 1,234.50}, {@code 1.234,50}, {@code 11'373.94}, {@code (50.00)}, {@code 50.00-}, {@code -$50}, {@code 50.00 DR},
     * {@code UGX 1 000/=}; null when the cell is not one plain figure (also {@code 1.2E+07}, which has lost digits).
     */
    static BigDecimal amount(String raw, boolean commaDecimal) {
        String v = raw == null ? "" : raw.replace('\u2212', '-').replace('\u00a0', ' ').replace('\u202f', ' ').trim();
        if (v.isEmpty()) {
            return null;
        }
        Matcher marked = SIDE_SUFFIX.matcher(v);
        if (marked.matches()) {
            BigDecimal size = amount(marked.group(1), commaDecimal);
            return size == null ? null : "DR".equalsIgnoreCase(marked.group(2)) ? size.abs().negate() : size.abs();
        }
        Matcher m = FIGURE.matcher(v);
        if (!m.matches()) {
            return null;
        }
        boolean negative = m.group(1).contains("-") || m.group(3).contains("-")
                || m.group(1).contains("(") && m.group(3).contains(")");
        String n = m.group(2).replaceAll("[^0-9.,]", "");
        int dot = n.lastIndexOf('.');
        int comma = n.lastIndexOf(',');
        if (dot >= 0 && comma >= 0) {
            n = dot > comma ? n.replace(",", "") : n.replace(".", "").replace(',', '.');
        } else if (comma >= 0) {
            boolean grouping = n.length() - comma - 1 == 3 || comma != n.indexOf(',');
            n = grouping ? n.replace(",", "") : n.replace(',', '.');
        } else if (dot != n.indexOf('.') || dot >= 0 && commaDecimal && n.length() - dot - 1 == 3) {
            n = n.replace(".", "");
        }
        try {
            BigDecimal out = new BigDecimal(n);
            return negative ? out.negate() : out;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
