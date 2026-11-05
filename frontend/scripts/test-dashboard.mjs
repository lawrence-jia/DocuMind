import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import ts from "typescript";

const source = await readFile(new URL("../src/pages/admin/dashboard/dashboardModel.ts", import.meta.url), "utf8");
const compiled = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.ES2022, target: ts.ScriptTarget.ES2022 } }).outputText;
const { getTrendGranularity, formatPercent, formatNumber, formatDuration, formatTime, seriesForChart } = await import(`data:text/javascript;base64,${Buffer.from(compiled).toString("base64")}`);

test("time windows use the expected granularity", () => {
  assert.equal(getTrendGranularity("24h"), "hour");
  assert.equal(getTrendGranularity("7d"), "day");
  assert.equal(getTrendGranularity("30d"), "day");
});

test("missing values remain distinct from zero", () => {
  assert.equal(formatPercent(null), "—");
  assert.equal(formatPercent(0), "0.0%");
  assert.equal(formatNumber(null), "—");
  assert.equal(formatNumber(0), "0");
  assert.equal(formatDuration(null), "—");
  assert.equal(formatDuration(2340), "2.34s");
  assert.equal(formatTime(null), "—");
  assert.notEqual(formatTime(1700000000000), "—");
});

test("null and omitted buckets become chart gaps, never zero", () => {
  const input = { granularity: "hour", series: [{ name: "avgLatency", data: [
    { ts: 0, value: 100 }, { ts: 3600000, value: null }, { ts: 10800000, value: 200 }
  ] }] };
  const before = JSON.stringify(input);
  const result = seriesForChart(input);
  assert.deepEqual(result[0].data, [
    { ts: 0, value: 100 }, { ts: 3600000, value: null },
    { ts: 7200000, value: null }, { ts: 10800000, value: 200 }
  ]);
  assert.equal(JSON.stringify(input), before);
});

test("quality series styles and labels do not depend on order", () => {
  const input = [{ name: "error", data: [] }, { name: "slow", data: [] }];
  const styles = (series) => Object.fromEntries(seriesForChart({ series }, true).map(({ name, tone, lineStyle }) => [name, [tone, lineStyle]]));
  assert.deepEqual(styles(input), styles([...input].reverse()));
  assert.notDeepEqual(styles(input)["失败率"], styles(input)["慢响应率"]);
});

test("window snapshots are committed with their corresponding trends", async () => {
  const hook = await readFile(new URL("../src/pages/admin/dashboard/useDashboardData.ts", import.meta.url), "utf8");
  assert.ok(hook.indexOf("setOverview(overviewData)") > hook.indexOf("await Promise.all([\n          getDashboardTrends"));
  assert.match(hook, /setTrends\(nextTrends\)/);
  assert.match(hook, /setLastUpdated\(overviewData\.updatedAt/);
  assert.doesNotMatch(hook, /Date\.now\(\)/);
});
