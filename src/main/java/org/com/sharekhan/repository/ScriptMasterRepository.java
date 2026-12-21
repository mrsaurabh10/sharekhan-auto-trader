// ScriptMasterRepository.java
package org.com.sharekhan.repository;

import org.com.sharekhan.entity.ScriptMasterEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ScriptMasterRepository extends JpaRepository<ScriptMasterEntity, Integer> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from ScriptMasterEntity s where s.scripCode = :code")
    Optional<ScriptMasterEntity> lockByScripCode(@Param("code") int code);

    boolean existsByTickSizeIsNull();
    Optional<ScriptMasterEntity> findByTradingSymbol(String tradingSymbol);

    Optional<ScriptMasterEntity> findByTradingSymbolAndStrikePriceAndOptionTypeAndExpiry(
            String tradingSymbol,
            Double strikePrice,
            String optionType,
            String expiry
    );


    void deleteAll();

    @Query("SELECT DISTINCT s.exchange FROM ScriptMasterEntity s")
    List<String> findDistinctExchanges();

    @Query("SELECT s.expiry FROM ScriptMasterEntity s WHERE UPPER(s.tradingSymbol) = UPPER(:symbol) AND ABS(s.strikePrice - :strikePrice) < 0.001 AND s.optionType = :optionType")
    List<String> findAllExpiriesByTradingSymbolAndStrikePriceAndOptionType(
            @Param("symbol") String symbol,
            @Param("strikePrice") Double strikePrice,
            @Param("optionType") String optionType
    );

    @Query("SELECT DISTINCT s.expiry FROM ScriptMasterEntity s WHERE UPPER(s.tradingSymbol) = UPPER(:symbol) AND UPPER(s.optionType) = UPPER(:optionType) AND s.strikePrice IS NOT NULL AND s.expiry IS NOT NULL")
    List<String> findAllOptionExpiriesByTradingSymbolAndOptionType(
            @Param("symbol") String symbol,
            @Param("optionType") String optionType
    );

    @Query("SELECT DISTINCT s.strikePrice FROM ScriptMasterEntity s WHERE UPPER(s.tradingSymbol) = UPPER(:symbol) AND UPPER(s.optionType) = UPPER(:optionType) AND s.expiry = :expiry AND s.strikePrice IS NOT NULL")
    List<Double> findStrikePricesByTradingSymbolAndOptionTypeAndExpiry(
            @Param("symbol") String symbol,
            @Param("optionType") String optionType,
            @Param("expiry") String expiry
    );

    /** Symbols with a listed NSE F&O option contract.  The strategy resolves the matching NC/BC spot row separately. */
    @Query("SELECT DISTINCT UPPER(s.tradingSymbol) FROM ScriptMasterEntity s "
            + "WHERE s.strikePrice IS NOT NULL AND s.expiry IS NOT NULL "
            + "AND UPPER(s.optionType) IN ('CE', 'PE')")
    List<String> findDistinctOptionUnderlyingSymbols();

    /** Stock-only F&O option underlyings. Index options use instrument type OI and are excluded. */
    @Query("SELECT DISTINCT UPPER(s.tradingSymbol) FROM ScriptMasterEntity s "
            + "WHERE s.strikePrice IS NOT NULL AND s.expiry IS NOT NULL "
            + "AND UPPER(s.optionType) IN ('CE', 'PE') AND UPPER(s.instrumentType) = 'OS' "
            + "AND UPPER(s.exchange) IN ('NF', 'NFO')")
    List<String> findDistinctOptionStockUnderlyingSymbols();

    @Query("select s from ScriptMasterEntity s where upper(s.tradingSymbol)=:symbol and upper(s.optionType)='CE' "
            + "and upper(s.instrumentType)='OS' and upper(s.exchange) in ('NF','NFO') and s.expiry is not null")
    List<ScriptMasterEntity> findBtstStockCalls(@Param("symbol") String symbol);

    List<ScriptMasterEntity> findByExchange(String exchange);

    @Query("SELECT DISTINCT s.strikePrice FROM ScriptMasterEntity s WHERE s.exchange = :exchange AND s.tradingSymbol = :instrument AND s.strikePrice IS NOT NULL")
    List<String> findStrikePrices(@Param("exchange") String exchange, @Param("instrument") String instrument);

    List<ScriptMasterEntity> findByExchangeAndTradingSymbolAndStrikePrice(String exchange, String symbol, Double strikePrice);

    // Find script where expiry IS NULL (used for equities where strikePrice == 0.0)
    @Query("SELECT s FROM ScriptMasterEntity s WHERE s.tradingSymbol = :symbol AND s.strikePrice = :strikePrice AND s.expiry IS NULL AND (:optionType IS NULL OR s.optionType = :optionType)")
    Optional<ScriptMasterEntity> findByTradingSymbolAndStrikePriceAndExpiryIsNull(
            @Param("symbol") String symbol,
            @Param("strikePrice") Double strikePrice,
            @Param("optionType") String optionType
    );

    // Find all scripts for an exchange where strikePrice IS NULL and expiry IS NULL (used for NC/BC instrument list)
    @Query("SELECT s FROM ScriptMasterEntity s WHERE s.exchange = :exchange AND s.strikePrice IS NULL AND s.expiry IS NULL")
    List<ScriptMasterEntity> findByExchangeAndStrikePriceIsNullAndExpiryIsNull(@Param("exchange") String exchange);

    // Case-insensitive variant (handles 'nc', 'Nc', trailing spaces, etc.)
    @Query("SELECT s FROM ScriptMasterEntity s WHERE UPPER(TRIM(s.exchange)) = :exchangeUpper AND s.strikePrice IS NULL AND s.expiry IS NULL")
    List<ScriptMasterEntity> findByExchangeAndStrikePriceIsNullAndExpiryIsNullIgnoreCase(@Param("exchangeUpper") String exchangeUpper);

    @Query("SELECT s FROM ScriptMasterEntity s WHERE UPPER(TRIM(s.exchange)) = :exchangeUpper")
    List<ScriptMasterEntity> findByExchangeIgnoreCase(@Param("exchangeUpper") String exchangeUpper);

    List<ScriptMasterEntity> findByExchangeIgnoreCaseAndTradingSymbolIgnoreCase(String exchange, String tradingSymbol);

    // Find script where strikePrice IS NULL and expiry IS NULL for a specific exchange (used for NC/BC equities)
    @Query("SELECT s FROM ScriptMasterEntity s WHERE s.exchange = :exchange AND s.tradingSymbol = :symbol AND s.strikePrice =0.0 AND s.expiry IS NULL")
    Optional<ScriptMasterEntity> findByExchangeAndTradingSymbolAndStrikePriceIsNullAndExpiryIsNull(
            @Param("exchange") String exchange,
            @Param("symbol") String symbol
    );
    
    ScriptMasterEntity findByScripCode(Integer scripCode);
}
