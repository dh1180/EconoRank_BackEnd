package com.statagora;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class EconomyController {
  static final List<String> ALL_METRICS =
      List.of("gdp", "gdppc", "ppp", "ppppc", "growth", "inflation", "debt", "unemployment", "pop");
  static final Set<String> ALLOWED_METRICS = Set.copyOf(ALL_METRICS);

  private final JdbcTemplate db;
  private final GeoCountryService geo;

  EconomyController(JdbcTemplate db, GeoCountryService geo) {
    this.db = db;
    this.geo = geo;
  }

  private static final String SELECT =
      """
SELECT c.code,c.name,c.region,o.indicator_code AS indicator,o.amount AS "value",o.reference_year AS "year",
i.unit,o.provider AS provider,o.observation_status AS "status",d.source AS source,
CASE WHEN d.source_url='' THEN i.source_url ELSE d.source_url END AS "sourceUrl",
d.retrieved_at AS "retrievedAt",d.published_at AS "publishedAt",d.edition AS edition
FROM observation o JOIN country c ON c.code=o.country_code JOIN indicator i ON i.code=o.indicator_code
JOIN dataset_release d ON d.id=o.release_id
""";

  @GetMapping("/health")
  Map<String, String> health() {
    db.queryForObject("SELECT 1", Integer.class);
    return Map.of("status", "ok");
  }

  @GetMapping("/geo")
  Map<String, Object> geo(jakarta.servlet.http.HttpServletRequest request) {
    String countryCode = geo.detectCountryIso3(request);
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("countryCode", countryCode);
    return res;
  }

  @GetMapping("/indicators")
  List<Map<String, Object>> indicators() {
    return db.queryForList(
        "SELECT code,name,unit,source_url AS \"sourceUrl\" FROM indicator ORDER BY code");
  }

  @GetMapping("/years")
  List<Integer> years(
      @RequestParam(defaultValue = "gdp") String indicator,
      @RequestParam(defaultValue = "auto") String source) {
    metric(indicator);
    return db.queryForList(
        "SELECT DISTINCT reference_year FROM observation WHERE indicator_code=? AND provider=?"
            + " ORDER BY reference_year DESC",
        Integer.class,
        indicator,
        provider(indicator, source));
  }

  @GetMapping("/countries")
  List<Map<String, Object>> countries() {
    return db.queryForList("SELECT * FROM country WHERE code NOT IN ('KOS','WBG') ORDER BY name");
  }

  @GetMapping("/rankings")
  Map<String, Object> rankings(
      @RequestParam(defaultValue = "gdp") String indicator,
      @RequestParam(required = false) Integer year,
      @RequestParam(defaultValue = "auto") String source,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "25") int size) {
    metric(indicator);
    pagination(page, size);
    String provider = provider(indicator, source);
    int selected = year == null ? latestYear(indicator, provider) : year;
    year(selected);
    var rows =
        db.queryForList(
            "SELECT RANK() OVER (ORDER BY t.\"value\" DESC) AS \"rank\",t.* FROM ("
                + SELECT
                + " WHERE o.indicator_code=? AND o.reference_year=? AND o.provider=?) t ORDER BY"
                + " t.\"value\" DESC,t.code LIMIT ? OFFSET ?",
            indicator,
            selected,
            provider,
            size,
            page * size);
    int total =
        db.queryForObject(
            "SELECT COUNT(*) FROM observation WHERE indicator_code=? AND reference_year=? AND"
                + " provider=?",
            Integer.class,
            indicator,
            selected,
            provider);
    return Map.of(
        "items",
        rows,
        "page",
        page,
        "size",
        size,
        "total",
        total,
        "indicator",
        indicator,
        "year",
        selected,
        "source",
        provider.equals("imf") ? "IMF WEO" : "World Bank WDI",
        "provider",
        provider);
  }

  @GetMapping("/countries/{code}")
  Map<String, Object> country(
      @PathVariable String code, @RequestParam(defaultValue = "auto") String source) {
    var countries = db.queryForList("SELECT * FROM country WHERE code=?", code);
    if (countries.isEmpty()) throw ApiErrors.missing();
    return Map.of(
        "country", countries.get(0), "observations", observations(List.of(code), null, source));
  }

  @GetMapping("/compare")
  Map<String, Object> compare(
      @RequestParam String countries,
      @RequestParam(required = false) Integer year,
      @RequestParam(defaultValue = "auto") String source) {
    int selected = year == null ? latestYear("gdp", provider("gdp", source)) : year;
    year(selected);
    var codes = Arrays.stream(countries.split(",", -1)).distinct().toList();
    if (codes.size() < 2
        || codes.size() > 5
        || codes.stream().anyMatch(c -> !c.matches("[A-Z]{3}")))
      throw ApiErrors.bad("Choose 2 to 5 ISO3 country codes");
    for (String code : codes)
      if (db.queryForObject("SELECT COUNT(*) FROM country WHERE code=?", Integer.class, code) == 0)
        throw ApiErrors.missing();
    return Map.of(
        "countries", codes, "year", selected, "items", observations(codes, selected, source));
  }

  @GetMapping("/compare/series")
  Map<String, Object> compareSeries(
      @RequestParam String countries,
      @RequestParam(defaultValue = "auto") String source) {
    var codes = Arrays.stream(countries.split(",", -1)).distinct().toList();
    if (codes.size() < 2
        || codes.size() > 5
        || codes.stream().anyMatch(c -> !c.matches("[A-Z]{3}")))
      throw ApiErrors.bad("Choose 2 to 5 ISO3 country codes");
    for (String code : codes)
      if (db.queryForObject("SELECT COUNT(*) FROM country WHERE code=?", Integer.class, code) == 0)
        throw ApiErrors.missing();
    return Map.of("countries", codes, "items", observations(codes, null, source));
  }

  @GetMapping("/rankings/series")
  Map<String, Object> rankingsSeries(
      @RequestParam(defaultValue = "gdp") String indicator,
      @RequestParam(defaultValue = "auto") String source) {
    metric(indicator);
    String provider = provider(indicator, source);
    var countries =
        db.queryForList(
            "SELECT code, name, region FROM country WHERE code NOT IN ('KOS','WBG') ORDER BY code");
    Map<Integer, List<Map<String, Object>>> byYear = new TreeMap<>();
    db.query(
        "SELECT o.reference_year, o.country_code, o.amount, o.observation_status"
            + " FROM observation o WHERE o.indicator_code=? AND o.provider=?"
            + " AND o.country_code NOT IN ('KOS','WBG')"
            + " ORDER BY o.reference_year ASC, o.amount DESC, o.country_code ASC",
        rs -> {
          int yr = rs.getInt(1);
          byYear
              .computeIfAbsent(yr, k -> new ArrayList<>())
              .add(
                  Map.of(
                      "code", rs.getString(2),
                      "value", rs.getBigDecimal(3),
                      "status", rs.getString(4)));
        },
        indicator,
        provider);
    return Map.of(
        "indicator", indicator,
        "source", "IMF WEO",
        "provider", provider,
        "countries", countries,
        "years", byYear);
  }

  @GetMapping("/data/status")
  Map<String, Object> status() {
    return Map.of(
        "refreshIntervalHours",
        24,
        "sources",
        db.queryForList(
            "SELECT provider,checked_at AS \"checkedAt\",succeeded_at AS"
                + " \"succeededAt\",status,message FROM data_sync_state"),
        "releases",
        db.queryForList(
            "SELECT DISTINCT d.source,d.edition,d.published_at AS \"publishedAt\",d.retrieved_at AS"
                + " \"retrievedAt\",o.provider FROM dataset_release d JOIN observation o ON"
                + " o.release_id=d.id ORDER BY d.retrieved_at DESC"));
  }

  private List<Map<String, Object>> observations(List<String> codes, Integer year, String source) {
    String placeholders = String.join(",", Collections.nCopies(codes.size(), "?"));
    var result = new ArrayList<Map<String, Object>>();
    for (String metric : ALL_METRICS) {
      var args = new ArrayList<Object>(codes);
      args.add(metric);
      args.add(provider(metric, source));
      if (year != null) args.add(year);
      result.addAll(
          db.queryForList(
              SELECT
                  + " WHERE c.code IN ("
                  + placeholders
                  + ") AND o.indicator_code=? AND o.provider=?"
                  + (year == null ? "" : " AND o.reference_year=?")
                  + " ORDER BY o.reference_year,c.code",
              args.toArray()));
    }
    return result;
  }

  private String provider(String indicator, String source) {
    if (!Set.of("auto", "imf").contains(source)) throw ApiErrors.bad("Unknown source");
    return "imf";
  }

  private int latestYear(String metric, String provider) {
    Integer year =
        db.queryForObject(
            "SELECT MAX(reference_year) FROM observation WHERE indicator_code=? AND provider=? AND"
                + " reference_year<=?",
            Integer.class,
            metric,
            provider,
            Year.now(ZoneOffset.UTC).getValue());
    if (year == null) throw ApiErrors.missing();
    return year;
  }

  static void pagination(int page, int size) {
    if (page < 0 || page > 10000 || size < 1 || size > 100)
      throw ApiErrors.bad("page 0–10000; size 1–100");
  }

  private void metric(String code) {
    if (!ALLOWED_METRICS.contains(code)) throw ApiErrors.bad("Unknown indicator");
  }

  private void year(int year) {
    if (year < 1960 || year > 2100) throw ApiErrors.bad("Invalid year");
  }
}
