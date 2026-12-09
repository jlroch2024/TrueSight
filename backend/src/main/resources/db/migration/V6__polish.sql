-- Table changes after the course: lookups that read every row, one ticker per portfolio, and 40-F annual reports.

-- Every relationship, AI call and timeline row of one report, and every holding of one company, is found by these
-- columns: without an index each lookup reads the whole table.
CREATE INDEX relationships_report_idx ON relationships (report_id);
CREATE INDEX past_relationships_report_idx ON past_relationships (report_id);
CREATE INDEX ai_calls_report_idx ON ai_calls (report_id);
CREATE INDEX holdings_company_idx ON holdings (company_id);

-- A portfolio holds each ticker once. Add Holding always refused a second one, but a CSV upload once let a ticker in
-- twice: the earliest row of each ticker is kept, and the rest are removed before the rule is added.
DELETE FROM holdings duplicate
USING holdings kept
WHERE duplicate.portfolio_id = kept.portfolio_id
  AND duplicate.ticker = kept.ticker
  AND duplicate.id > kept.id;
ALTER TABLE holdings ADD CONSTRAINT holdings_portfolio_id_ticker_key UNIQUE (portfolio_id, ticker);

-- A Canadian company files its annual report with the SEC as a 40-F.
ALTER TABLE reports DROP CONSTRAINT reports_form_check;
ALTER TABLE reports ADD CONSTRAINT reports_form_check CHECK (form IN ('10-K', '20-F', '40-F'));
