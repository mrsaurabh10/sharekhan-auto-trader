package org.com.sharekhan.parser;

import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TelegramSignalParser implements TradingSignalParser {
    private static final Pattern QUICK_PATTERN = Pattern.compile(
            "^(?:(BUY|SELL)\\s+)?([A-Z0-9_\\-]+)\\s+([\\d\\.]+)\\s+(CE|PE|FUT|CALL|PUT)\\b.*$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TRADE_PATTERN = Pattern.compile(
            "^(?:BUY|SELL)?\\s*([A-Z0-9_\\-\\s]+?)\\s+([\\d\\.]+)\\s+(CE|PE)\\s+(above|abive|abv|abve|below|belwo|blow)\\s+([\\d\\.]+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern BREAKOUT_KEYWORD_PATTERN = Pattern.compile(
            "\\b(above|abive|abv|abve|below|belwo|blow)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STOCK_BAZAARI_TRADE_PATTERN = Pattern.compile(
            "\\bTRADE\\s*:\\s*([A-Z0-9_&\\-]+)\\s+"
                    + "(JANUARY|JAN|FEBRUARY|FEB|MARCH|MAR|APRIL|APR|MAY|JUNE|JUN|JULY|JUL|"
                    + "AUGUST|AUG|SEPTEMBER|SEP|OCTOBER|OCT|NOVEMBER|NOV|DECEMBER|DEC)\\s+"
                    + "([\\d.]+)\\s+(CE|PE)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STOCK_BAZAARI_TRIGGER_PATTERN = Pattern.compile(
            "\\bTRIGGER\\s+PRICE\\s*:\\s*(?:BUY|SELL)?\\s*"
                    + "(?:ABOVE|ABIVE|ABV|ABVE|BELOW|BELWO|BLOW)\\s*([\\d.]+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STOCK_BAZAARI_TARGET_PATTERN = Pattern.compile(
            "\\bTARGET\\s*:\\s*([\\d.]+)(?:\\s*/\\s*([\\d.]+))?(?:\\s*/\\s*([\\d.]+))?",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STOCK_BAZAARI_STOP_LOSS_PATTERN = Pattern.compile(
            "\\bSL\\s*:\\s*([\\d.]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern STOCK_BAZAARI_EQUITY_TRADE_PATTERN = Pattern.compile(
            "\\bTRADE\\s*:\\s*([A-Z0-9_&\\-]+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern STOCK_BAZAARI_EQUITY_TRIGGER_PATTERN = Pattern.compile(
            "\\bTRIGGER\\s+PRICE\\s*:\\s*BUY\\s*"
                    + "(?:ABOVE|ABIVE|ABV|ABVE)\\s*([\\d.]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TSL_KEYWORD_PATTERN = Pattern.compile(
            "\\b(?:TSL|TRAIL(?:ING)?\\s*(?:SL|STOP(?:\\s*LOSS)?))\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LOTS_PATTERN = Pattern.compile(
            "\\b(?:(\\d+)[ \\t]*LOTS?|LOTS?[ \\t]*(\\d+))\\b", Pattern.CASE_INSENSITIVE);

    @Override
    public Map<String, Object> parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }

        // Remove HERO-ZERO keyword from text
        String cleanedText = text.replaceAll("(?i)HERO-ZERO", "").trim();

        String[] linesArr = cleanedText.split("\n");
        List<String> lines = Arrays.stream(linesArr)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());

        String normalizedForQuick = cleanedText.replace("\n", " ").replaceAll("\\s+", " ").trim();
        Map<String, Object> stockBazaariResult = parseStockBazaariSignal(normalizedForQuick);
        if (stockBazaariResult != null) {
            return stockBazaariResult;
        }

        Map<String, Object> stockBazaariEquityResult = parseStockBazaariEquitySignal(normalizedForQuick);
        if (stockBazaariEquityResult != null) {
            return stockBazaariEquityResult;
        }

        if (!normalizedForQuick.isEmpty() && !containsBreakoutKeyword(normalizedForQuick)) {
            Matcher quickMatcher = QUICK_PATTERN.matcher(normalizedForQuick);
            if (quickMatcher.matches()) {
                String actionQuick = quickMatcher.group(1);
                if (actionQuick == null || actionQuick.isBlank()) {
                    actionQuick = "BUY";
                } else {
                    actionQuick = actionQuick.toUpperCase(Locale.ROOT);
                }
                String symbolQuick = quickMatcher.group(2).toUpperCase(Locale.ROOT);
                String strikeQuick = quickMatcher.group(3);
                String optionTypeQuick = quickMatcher.group(4).toUpperCase(Locale.ROOT);
                if ("CALL".equals(optionTypeQuick)) {
                    optionTypeQuick = "CE";
                } else if ("PUT".equals(optionTypeQuick)) {
                    optionTypeQuick = "PE";
                }

                Map<String, Object> quickResult = new LinkedHashMap<>();
                quickResult.put("source", "telegram");
                quickResult.put("action", actionQuick);
                quickResult.put("symbol", symbolQuick);
                quickResult.put("strike", strikeQuick);
                quickResult.put("optionType", optionTypeQuick);
                quickResult.put("quickTrade", true);
                quickResult.put("intraday", true);

                Pattern qtyPattern = Pattern.compile("\\b(?:(\\d+)\\s*(?:LOTS?|LOT|QTY|QUANTITY)|(?:LOTS?|LOT|QTY|QUANTITY)\\s*(\\d+))\\b", Pattern.CASE_INSENSITIVE);
                Matcher qtyMatcher = qtyPattern.matcher(normalizedForQuick);
                if (qtyMatcher.find()) {
                    try {
                        String qtyText = qtyMatcher.group(1) != null ? qtyMatcher.group(1) : qtyMatcher.group(2);
                        int qty = Integer.parseInt(qtyText);
                        quickResult.put("quantity", qty);
                    } catch (NumberFormatException ignored) {
                    }
                }
                return quickResult;
            }
        }

        // Find the first line that matches the trade regex
        // Updated regex to handle optional BUY/SELL prefix, capture symbol correctly, and handle decimal strike
        String tradeLine = lines.stream()
                .filter(line -> TRADE_PATTERN.matcher(line).find())
                .findFirst()
                .orElse(null);

        if (tradeLine == null) {
            return null; // no valid trade info found
        }

        Matcher matcher = TRADE_PATTERN.matcher(tradeLine);
        if (!matcher.find()) {
            return null;
        }

        String action = "BUY";
        // Group 1 is the symbol
        String symbol = matcher.group(1).toUpperCase().trim();
        // Group 2 is the strike
        String strike = matcher.group(2);
        // Group 3 is Option Type
        String optionType = matcher.group(3).toUpperCase();
        // Group 5 is Entry Price
        Double entry = tryParseDouble(matcher.group(5));

        // Updated filter to include lines starting with "TARGET" as well as "TGT"
        Optional<String> targetLine = lines.stream()
                .filter(l -> {
                    String upper = l.toUpperCase();
                    return upper.startsWith("TGT") || upper.startsWith("TARGET");
                })
                .findFirst();

        String target1 = null;
        String target2 = null;
        String target3 = null;

        if (targetLine.isPresent()) {
            String targetLineVal = targetLine.get();
            // Replace TGT/TARGET prefix and separators like - or : with space
            // Updated to handle combinations like "TARGET :-"
            String targetsStr = targetLineVal.replaceAll("(?i)^TGT[\\s:\\-]*", "")
                                             .replaceAll("(?i)^TARGET[\\s:\\-]*", "").trim();
            
            String[] targets = targetsStr.split("[/\\s]+"); // Split by slash or space
            target1 = targets.length > 0 ? targets[0].trim() : null;
            target2 = targets.length > 1 ? targets[1].trim() : null;
            target3 = targets.length > 2 ? targets[2].trim() : null;
        }

        Optional<String> slLine = lines.stream()
                .filter(l -> l.toUpperCase().startsWith("SL"))
                .findFirst();

        String stopLossText = null;

        if (slLine.isPresent()) {
            String slVal = slLine.get();
            // Replace SL prefix and separators
            // Updated to handle combinations like "SL :-"
            stopLossText = slVal.replaceAll("(?i)^SL[\\s:\\-]*", "").trim();
        }

        Integer quantity = null;
        // Preserve line boundaries here.  Flattening the message makes an SL
        // value on one line look like '<SL> LOTS' when the next line starts
        // with LOTS, e.g. 'SL 35\nLOTS 2' incorrectly becomes 35 lots.
        Matcher lotsMatcher = LOTS_PATTERN.matcher(cleanedText);
        if (lotsMatcher.find()) {
            String lotsText = lotsMatcher.group(1) != null ? lotsMatcher.group(1) : lotsMatcher.group(2);
            try {
                quantity = Integer.parseInt(lotsText);
            } catch (NumberFormatException ignored) {
                // Leave quantity unset so the user's configured lot size applies.
            }
        }

        Double stopLoss = stopLossText != null ?
                Optional.ofNullable(tryParseDouble(stopLossText)).orElse(entry != null ? entry * 0.90 : 0.0) :
                (entry != null ? entry * 0.10 : 0.0);

        Double firstTarget = tryParseDouble(target1);
        if (entry != null && hasReversedStopLoss(stopLoss, firstTarget, optionType)) {
            // A Telegram typo such as SL 1440 instead of 144 must not later be used as an option exit price.
            stopLoss = entry * 0.90d;
        }

        if (action == null || symbol == null || strike == null || optionType == null || entry == null) {
            return null;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "telegram");
        result.put("action", action);
        result.put("symbol", symbol);
        result.put("strike", strike);
        result.put("optionType", optionType);
        result.put("entry", entry);
        result.put("target1", target1);
        result.put("target2", target2);
        result.put("target3", target3);
        result.put("stopLoss", stopLoss);
        TelegramExpiry.parseInto(result, lines.stream().filter(line -> !line.equals(tradeLine)));
        result.put("exchange", null);

        // Set intraday false if "BTST" present anywhere in original message
        boolean intraday = !text.toUpperCase().contains("BTST");
        result.put("intraday", intraday);

        boolean hasMultipleTargets = tryParseDouble(target2) != null || tryParseDouble(target3) != null;
        boolean tslRequested = TSL_KEYWORD_PATTERN.matcher(normalizedForQuick).find();
        // Telegram recommendations with multiple targets and lots are staged by default:
        // book a portion at each target and protect the remaining position.
        boolean defaultTsl = quantity != null && quantity > 1 && hasMultipleTargets;
        if (tslRequested || defaultTsl) {
            result.put("tslEnabled", true);
        }
        
        // Pass quantity/lots in "quantity" field
        if (quantity != null) {
            result.put("quantity", quantity);
        }

        return result;
    }

    /**
     * Stock Bazaari equity calls use the same Trigger/Target/SL layout as its
     * option calls, but the Trade line contains only the cash-market symbol.
     * They are delivery trades on NSE (NC), never intraday option trades.
     */
    private Map<String, Object> parseStockBazaariEquitySignal(String normalizedText) {
        Matcher tradeMatcher = STOCK_BAZAARI_EQUITY_TRADE_PATTERN.matcher(normalizedText);
        Matcher triggerMatcher = STOCK_BAZAARI_EQUITY_TRIGGER_PATTERN.matcher(normalizedText);
        if (!tradeMatcher.find() || !triggerMatcher.find()) {
            return null;
        }

        Matcher targetMatcher = STOCK_BAZAARI_TARGET_PATTERN.matcher(normalizedText);
        Matcher stopLossMatcher = STOCK_BAZAARI_STOP_LOSS_PATTERN.matcher(normalizedText);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "StockBazaari");
        result.put("action", "BUY");
        result.put("symbol", tradeMatcher.group(1).toUpperCase(Locale.ROOT));
        result.put("entry", tryParseDouble(triggerMatcher.group(1)));
        result.put("exchange", "NC");
        result.put("intraday", false);
        result.put("tslEnabled", true);
        if (targetMatcher.find()) {
            result.put("target1", targetMatcher.group(1));
            result.put("target2", targetMatcher.group(2));
            result.put("target3", targetMatcher.group(3));
        }
        if (stopLossMatcher.find()) {
            result.put("stopLoss", tryParseDouble(stopLossMatcher.group(1)));
        }
        return result;
    }

    /**
     * Stock Bazaari publishes the contract month between the underlying and
     * strike, for example {@code Trade: LODHA AUG 1160 CE}. Keep that month
     * when resolving the contract; otherwise order placement selects the
     * nearest expiry for the same strike.
     */
    private Map<String, Object> parseStockBazaariSignal(String normalizedText) {
        Matcher tradeMatcher = STOCK_BAZAARI_TRADE_PATTERN.matcher(normalizedText);
        Matcher triggerMatcher = STOCK_BAZAARI_TRIGGER_PATTERN.matcher(normalizedText);
        if (!tradeMatcher.find() || !triggerMatcher.find()) {
            return null;
        }

        Matcher targetMatcher = STOCK_BAZAARI_TARGET_PATTERN.matcher(normalizedText);
        Matcher stopLossMatcher = STOCK_BAZAARI_STOP_LOSS_PATTERN.matcher(normalizedText);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "StockBazaari");
        result.put("action", "BUY");
        result.put("symbol", tradeMatcher.group(1).toUpperCase(Locale.ROOT));
        result.put("strike", tradeMatcher.group(3));
        result.put("optionType", tradeMatcher.group(4).toUpperCase(Locale.ROOT));
        result.put("entry", tryParseDouble(triggerMatcher.group(1)));
        TelegramExpiry.parseInto(result, Stream.of(tradeMatcher.group(2)));
        result.put("exchange", null);
        result.put("intraday", true);
        if (targetMatcher.find()) {
            result.put("target1", targetMatcher.group(1));
            result.put("target2", targetMatcher.group(2));
            result.put("target3", targetMatcher.group(3));
        }
        if (stopLossMatcher.find()) {
            result.put("stopLoss", tryParseDouble(stopLossMatcher.group(1)));
        }
        return result;
    }

    private boolean hasReversedStopLoss(Double stopLoss, Double target, String optionType) {
        if (stopLoss == null || target == null || optionType == null || stopLoss <= 0d || target <= 0d) {
            return false;
        }
        if ("CE".equalsIgnoreCase(optionType)) {
            return stopLoss > target;
        }
        // Telegram option signals express both CE and PE levels as option
        // premiums. A PE stop below its target is therefore normal (for
        // example: entry 93, SL 65, target 110), not a reversed spot-price
        // stop. Keep the explicit user-provided PE stop unchanged.
        return false;
    }

    private boolean containsBreakoutKeyword(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return BREAKOUT_KEYWORD_PATTERN.matcher(text).find();
    }

    private Double tryParseDouble(String val) {
        try {
            return Double.parseDouble(val);
        } catch (Exception e) {
            return null;
        }
    }
}
