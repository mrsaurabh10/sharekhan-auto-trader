package org.com.sharekhan.strategy.instrument;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="threecandle.browser",matches=".+")
class StrategyInstrumentPickerBrowserTest {
    @Test void switchingExchangesClearsTheSymbolAndDiscardsOlderLookupResults() {
        try(var playwright=Playwright.create();var browser=playwright.chromium().launch(new BrowserType.LaunchOptions()
                .setHeadless(true).setExecutablePath(Path.of(System.getProperty("threecandle.browser"))))) {
            var page=browser.newPage();
            page.setContent("""
                <html><head><style>body{font:16px system-ui;margin:48px;max-width:700px}label{display:block;margin:20px 0}select{display:block;width:100%;padding:12px}small{color:#555}</style></head><body>
                <h1>Three Candles</h1><form><label id="manual">Symbol<input name="symbol" required></label>
                <div id="picker" hidden><label>Exchange<select name="exchange" data-instrument-exchange><option value="NC">NSE</option><option value="BC">BSE</option><option value="MX">MCX</option></select></label>
                <label>Symbol<select data-instrument-symbol></select></label><small data-instrument-status></small></div></form></body></html>
                """);
            page.addScriptTag(new Page.AddScriptTagOptions().setPath(Path.of("src/main/resources/static/strategy-instruments.js")));
            page.evaluate("""
                () => {window.pending=[];window.picker=StrategyInstrumentPicker.mount(document.querySelector('#picker'),document.querySelector('input'),url=>new Promise(resolve=>pending.push({url,resolve})));
                window.ready=picker.configure({enabled:true,exchange:'NC',symbol:'NIFTY'});}
                """);
            assertTrue((boolean)page.evaluate("() => {try{picker.selection();return false}catch(e){return true}}"));
            page.evaluate("pending[0].resolve({symbols:['NIFTY','RELIANCE']})");
            page.waitForCondition(()->"NIFTY".equals(page.locator("[data-instrument-symbol]").inputValue()));
            assertEquals("NIFTY",page.locator("input").inputValue());assertTrue(page.locator("input").isDisabled());
            page.locator("[data-instrument-exchange]").selectOption("BC");
            assertEquals("",page.locator("input").inputValue());
            page.locator("[data-instrument-exchange]").selectOption("MX");
            page.evaluate("pending[2].resolve({symbols:['GOLD','NATURALGAS']})");
            page.waitForCondition(()->page.locator("[data-instrument-symbol] option").count()==3);
            page.locator("[data-instrument-symbol]").selectOption("NATURALGAS");
            page.evaluate("pending[1].resolve({symbols:['SENSEX']})");
            assertEquals("MX:NATURALGAS",page.evaluate("() => {const s=picker.selection();return s.exchange+':'+s.symbol}"));
            assertEquals("NATURALGAS",page.locator("input").inputValue());
            page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("/tmp/three-candle-selector.png")));
            page.evaluate("() => picker.configure({enabled:false})");
            assertFalse(page.locator("input").isDisabled());assertTrue(page.locator("#manual").isVisible());
            assertFalse(page.locator("#picker").isVisible());
        }
    }
}
