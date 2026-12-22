package michael.slf4j.investment.research.model;

public class IndicatorResult {
    // MA
    public double ma5 = Double.NaN;
    public double ma21 = Double.NaN;
    public double ma55 = Double.NaN;
    // BOLL (26,2)
    public double bollLower = Double.NaN;
    public double bollMid = Double.NaN;
    public double bollUpper = Double.NaN;
    // MACD (12,26,9)
    public double macdDiff = Double.NaN;
    public double macdDea = Double.NaN;
    public double macdMacd = Double.NaN;
    // RSI (6,12,24)
    public double rsi1 = Double.NaN;
    public double rsi2 = Double.NaN;
    public double rsi3 = Double.NaN;
    // ATR (15)
    public double atr = Double.NaN;
    // MFI (14)
    public double mfi = Double.NaN;
}