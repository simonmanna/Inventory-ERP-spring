package com.inventoryerp.accounting.application;

import com.inventoryerp.shared.web.ApiException;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Bank statement files into lines (INT-3): CSV and Excel tables with a header row ({@link BankStatementTable}), SWIFT
 * MT940 and ISO 20022 camt.053. Pure and unaware of the database. Amounts are signed: money in is positive, as
 * {@link BankReconciliationService} expects. Where a file states balances, the lines are checked against them.
 */
public final class BankStatementParser {

    public static final String CSV = "csv";
    public static final String EXCEL = "excel";
    public static final String MT940 = "mt940";
    public static final String CAMT053 = "camt053";

    private static final int MAX_LINES = 20_000;

    private static final Pattern MT_BALANCE = Pattern.compile("^([CD])\\d{6}([A-Z]{3})(\\d+(?:[,.]\\d*)?).*$",
            Pattern.DOTALL);
    private static final Pattern XML_ENCODING = Pattern.compile("^\\s*<\\?xml[^>]*encoding=[\"']([^\"']+)[\"']");

    private static final Pattern MT_TAG = Pattern.compile("^:(\\d{2}[A-Z]?):(.*)$");
    /** Value date, entry date (some banks leave four spaces), mark, funds code, amount (some leave the comma out). */
    private static final Pattern MT_61 = Pattern.compile(
            "^(\\d{6})(\\d{4}| {4})?\\s*(RC|RD|C|D)[A-Z]?(\\d+(?:[,.]\\d*)?)([NFS][A-Z0-9]{3})?(.*)$");

    /** A parsed line; {@code reference} may be null. */
    public record ParsedLine(LocalDate date, String reference, String description, BigDecimal amount) {}

    /**
     * The lines, the format found, what was skipped or looks wrong, the currencies the file states and the accounts it is
     * about (a table states none).
     */
    public record Parsed(String format, List<ParsedLine> lines, List<String> warnings, Set<String> currencies,
            Set<String> accounts) {}

    private BankStatementParser() {}

    /** Parses {@code content}; {@code format} null, blank or {@code auto} detects it. */
    public static Parsed parse(byte[] content, String format) {
        if (content == null || content.length == 0) {
            throw ApiException.badRequest("The statement file is empty");
        }
        Parsed parsed = read(content, format);
        if (parsed.lines().size() > MAX_LINES) {
            throw ApiException.badRequest("A statement file can hold at most " + MAX_LINES + " lines");
        }
        if (parsed.accounts().size() > 1) {
            throw ApiException.badRequest("The file holds statements of " + parsed.accounts().size()
                    + " bank accounts. Import one file for each account.");
        }
        if (parsed.lines().isEmpty()) {
            parsed.warnings().add("No transactions were found in the file");
        }
        return parsed;
    }

    private static Parsed read(byte[] content, String format) {
        // what the file is beats what was chosen: a workbook or a PDF is never text
        if (startsWith(content, 0x50, 0x4B, 0x03, 0x04) || startsWith(content, 0xD0, 0xCF, 0x11, 0xE0)) {
            return BankStatementTable.excel(content);
        }
        if (startsWith(content, '%', 'P', 'D', 'F')) {
            throw ApiException.badRequest("A PDF statement cannot be imported. Download the statement as Excel, CSV, MT940 or"
                    + " camt.053 from the bank.");
        }
        String text = decode(content).replace("\r\n", "\n").replace('\r', '\n');
        String kind = format == null || format.isBlank() || "auto".equals(format) ? detect(text) : format;
        return switch (kind) {
            case CSV -> BankStatementTable.csv(text);
            case MT940 -> mt940(text);
            case CAMT053 -> camt053(text);
            case EXCEL -> throw ApiException.badRequest("The file is not an Excel workbook. Save it as .xlsx or CSV.");
            default -> throw ApiException.badRequest("Unknown statement format " + kind);
        };
    }

    private static boolean startsWith(byte[] content, int... magic) {
        for (int i = 0; i < magic.length; i++) {
            if (i >= content.length || (content[i] & 0xFF) != magic[i]) {
                return false;
            }
        }
        return true;
    }

    /** UTF-16 by its mark, the encoding an XML file declares, UTF-8 when it is valid, else Windows-1252. */
    private static String decode(byte[] content) {
        if (startsWith(content, 0xFF, 0xFE) || startsWith(content, 0xFE, 0xFF)) {
            return new String(content, StandardCharsets.UTF_16);
        }
        if (startsWith(content, 0xEF, 0xBB, 0xBF)) {
            return new String(content, 3, content.length - 3, StandardCharsets.UTF_8);
        }
        Matcher declared = XML_ENCODING.matcher(new String(content, 0, Math.min(content.length, 200),
                StandardCharsets.ISO_8859_1));
        try {
            Charset charset = declared.find() ? Charset.forName(declared.group(1)) : StandardCharsets.UTF_8;
            return charset.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException | IllegalArgumentException e) {
            return new String(content, Charset.forName("windows-1252"));
        }
    }

    static String detect(String text) {
        String head = text.stripLeading();
        if (head.startsWith("<")) {
            return CAMT053;
        }
        return head.contains(":20:") && (head.contains(":61:") || head.contains(":60F:") || head.contains(":60M:")) ? MT940
                : CSV;
    }

    // ------------------------------------------------------------------ MT940

    private static Parsed mt940(String text) {
        List<String[]> tags = new ArrayList<>();
        for (String line : text.replace("{4::", "{4:\n:").split("\n")) {
            Matcher m = MT_TAG.matcher(line);
            if (m.matches()) {
                tags.add(new String[] {m.group(1), m.group(2)});
            } else if (!tags.isEmpty() && !line.startsWith("-}") && !line.equals("-") && !line.isBlank()) {
                String[] last = tags.getLast();
                last[1] = last[1] + "\n" + line;
            }
        }
        List<ParsedLine> lines = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> currencies = new java.util.TreeSet<>();
        Set<String> accounts = new java.util.TreeSet<>();
        BigDecimal running = null;
        for (int i = 0; i < tags.size(); i++) {
            String tag = tags.get(i)[0];
            String value = tags.get(i)[1];
            if ("25".equals(tag) || "25P".equals(tag)) {
                accounts.add(value.split("\n", 2)[0].trim());
            }
            Matcher balance = MT_BALANCE.matcher(value);
            if ((tag.startsWith("60") || tag.startsWith("62")) && balance.matches()) {
                BigDecimal stated = mtAmount(balance.group(3), "C".equals(balance.group(1)));
                currencies.add(balance.group(2));
                if (tag.startsWith("60")) {
                    running = stated;
                } else if (running != null) {
                    checkClosing(running, stated, warnings);
                    running = null;
                }
            }
            if (!"61".equals(tag)) {
                continue;
            }
            String first = value.split("\n", 2)[0];
            Matcher m = MT_61.matcher(first);
            LocalDate date = m.matches() ? mtDate(m.group(1), m.group(2)) : null;
            if (date == null) {
                warnings.add("Statement line skipped: " + first);
                continue;
            }
            BigDecimal amount = mtAmount(m.group(4), "C".equals(m.group(3)) || "RD".equals(m.group(3)));
            if (amount.signum() == 0) {
                continue; // an information line: nothing moved
            }
            running = running == null ? null : running.add(amount);
            String detail = i + 1 < tags.size() && "86".equals(tags.get(i + 1)[0])
                    ? tags.get(i + 1)[1].replace('\n', ' ').trim() : value.contains("\n")
                            ? value.substring(value.indexOf('\n') + 1).replace('\n', ' ').trim() : "";
            lines.add(new ParsedLine(date, mtReference(m.group(6)), orDash(detail), amount));
        }
        return new Parsed(MT940, lines, warnings, currencies, accounts);
    }

    private static BigDecimal mtAmount(String raw, boolean credit) {
        BigDecimal size = new BigDecimal(raw.replace(',', '.').replaceAll("\\.$", ""));
        return credit ? size : size.negate();
    }

    private static void checkClosing(BigDecimal reached, BigDecimal stated, List<String> warnings) {
        if (reached.compareTo(stated) != 0) {
            warnings.add("The opening balance and the lines give " + reached.toPlainString() + ", but the bank's closing"
                    + " balance is " + stated.toPlainString() + ". A line may be missing or skipped.");
        }
    }

    /** The day the bank booked the line (MMDD, in the year nearest the value date), as in its balances; else the value date. */
    private static LocalDate mtDate(String value, String entry) {
        LocalDate valued = day(2000 + Integer.parseInt(value.substring(0, 2)), value.substring(2));
        if (valued == null || entry == null || entry.isBlank()) {
            return valued;
        }
        LocalDate best = null;
        for (int year = valued.getYear() - 1; year <= valued.getYear() + 1; year++) {
            LocalDate d = day(year, entry);
            if (d != null && (best == null || Math.abs(ChronoUnit.DAYS.between(valued, d))
                    < Math.abs(ChronoUnit.DAYS.between(valued, best)))) {
                best = d;
            }
        }
        return best == null ? valued : best;
    }

    private static LocalDate day(int year, String monthDay) {
        try {
            return LocalDate.of(year, Integer.parseInt(monthDay.substring(0, 2)), Integer.parseInt(monthDay.substring(2, 4)));
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** {@code customer//bank}: the bank's reference when there is one, else the customer's unless NONREF. */
    private static String mtReference(String tail) {
        String t = tail == null ? "" : tail.trim();
        int slash = t.indexOf("//");
        String bank = slash >= 0 ? t.substring(slash + 2).trim() : "";
        if (!bank.isEmpty() && !"NONREF".equalsIgnoreCase(bank)) {
            return bank;
        }
        String own = slash >= 0 ? t.substring(0, slash).trim() : t;
        return own.isEmpty() || "NONREF".equalsIgnoreCase(own) ? null : own;
    }

    // ------------------------------------------------------------------ camt.053

    private static Parsed camt053(String text) {
        Document doc = xml(text);
        if (doc.getElementsByTagNameNS("*", "BkToCstmrStmt").getLength() == 0) {
            throw ApiException.badRequest("The file is XML, but not a camt.053 bank statement");
        }
        List<ParsedLine> lines = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> currencies = new java.util.TreeSet<>();
        NodeList entries = doc.getElementsByTagNameNS("*", "Ntry");
        for (int i = 0; i < entries.getLength(); i++) {
            Element e = (Element) entries.item(i);
            BigDecimal amount = decimal(first(e, "Amt"));
            String indicator = first(e, "CdtDbtInd");
            LocalDate date = camtDate(e);
            if (amount == null || date == null || indicator == null) {
                warnings.add("Entry " + (i + 1) + " skipped: no amount, direction or date");
                continue;
            }
            if ("PDNG".equals(first(e, "Sts"))) {
                warnings.add("Entry " + (i + 1) + " skipped: pending, not booked by the bank yet");
                continue;
            }
            String currency = ((Element) e.getElementsByTagNameNS("*", "Amt").item(0)).getAttribute("Ccy");
            if (!currency.isBlank()) {
                currencies.add(currency);
            }
            if (amount.signum() == 0) {
                continue; // an information line: nothing moved
            }
            // ISO 20022: the indicator is the direction of this entry; RvslInd only says that it undoes an earlier one
            // of the opposite direction, so it does not flip the sign.
            boolean credit = "CRDT".equals(indicator);
            String reference = first(e, "AcctSvcrRef");
            if (reference == null) {
                reference = first(e, "EndToEndId");
            }
            String detail = first(e, "AddtlNtryInf");
            if (detail == null) {
                detail = first(e, "Ustrd");
            }
            if (detail == null) {
                // no text: name the other side
                detail = inside(e, credit ? "Dbtr" : "Cdtr", "Nm");
            }
            lines.add(new ParsedLine(date, reference, orDash(detail == null ? "" : detail),
                    credit ? amount.abs() : amount.abs().negate()));
        }
        Set<String> accounts = new java.util.TreeSet<>();
        NodeList statements = doc.getElementsByTagNameNS("*", "Stmt");
        for (int i = 0; i < statements.getLength(); i++) {
            Element s = (Element) statements.item(i);
            String account = inside(s, "Acct", "IBAN");
            account = account != null ? account : inside(s, "Acct", "Id");
            if (account != null) {
                accounts.add(account);
            }
            checkBalances(s, warnings);
        }
        return new Parsed(CAMT053, lines, warnings, currencies, accounts);
    }

    /** Booked opening balance plus booked entries is the booked closing balance. */
    private static void checkBalances(Element statement, List<String> warnings) {
        BigDecimal opening = null;
        BigDecimal closing = null;
        NodeList balances = statement.getElementsByTagNameNS("*", "Bal");
        for (int i = 0; i < balances.getLength(); i++) {
            Element b = (Element) balances.item(i);
            BigDecimal size = decimal(first(b, "Amt"));
            String code = first(b, "Cd");
            if (size == null || code == null) {
                continue;
            }
            BigDecimal signed = "DBIT".equals(first(b, "CdtDbtInd")) ? size.negate() : size;
            if ("OPBD".equals(code) || "PRCD".equals(code) && opening == null) {
                opening = signed;
            } else if ("CLBD".equals(code)) {
                closing = signed;
            }
        }
        if (opening == null || closing == null) {
            return;
        }
        NodeList entries = statement.getElementsByTagNameNS("*", "Ntry");
        for (int i = 0; i < entries.getLength(); i++) {
            Element e = (Element) entries.item(i);
            BigDecimal size = decimal(first(e, "Amt"));
            if (size != null && !"PDNG".equals(first(e, "Sts"))) {
                opening = "DBIT".equals(first(e, "CdtDbtInd")) ? opening.subtract(size) : opening.add(size);
            }
        }
        checkClosing(opening, closing, warnings);
    }

    private static String inside(Element e, String parent, String name) {
        NodeList nodes = e.getElementsByTagNameNS("*", parent);
        return nodes.getLength() == 0 ? null : first((Element) nodes.item(0), name);
    }

    /** An XML decimal: always a point, never grouped. */
    private static BigDecimal decimal(String raw) {
        try {
            return raw == null ? null : new BigDecimal(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate camtDate(Element entry) {
        for (String parent : List.of("BookgDt", "ValDt")) {
            NodeList nodes = entry.getElementsByTagNameNS("*", parent);
            if (nodes.getLength() > 0) {
                String v = nodes.item(0).getTextContent().trim();
                if (v.length() >= 10) {
                    return BankStatementTable.date(v.substring(0, 10), false);
                }
            }
        }
        return null;
    }

    private static String first(Element e, String name) {
        NodeList nodes = e.getElementsByTagNameNS("*", name);
        if (nodes.getLength() == 0) {
            return null;
        }
        String v = nodes.item(0).getTextContent().trim();
        return v.isEmpty() ? null : v;
    }

    /** Parses with DTDs and external entities off (statement files are untrusted input). */
    private static Document xml(String text) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            return f.newDocumentBuilder().parse(new InputSource(new StringReader(text.strip())));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw ApiException.badRequest("The statement file is not valid camt.053 XML");
        }
    }

    private static String orDash(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }
}
