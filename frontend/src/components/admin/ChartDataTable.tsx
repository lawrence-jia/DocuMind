import type { TrendSeries } from "@/components/admin/SimpleLineChart";

type ChartDataTableProps = {
  series: TrendSeries[];
  formatValue?: (value: number) => string;
};

export function ChartDataTable({
  series,
  formatValue = (value) => String(value)
}: ChartDataTableProps) {
  const times = [...new Set(series.flatMap((item) => item.data.map((point) => point.ts)))].sort(
    (a, b) => a - b
  );
  const values = series.map((item) => new Map(item.data.map((point) => [point.ts, point.value])));
  if (!times.length) return null;

  return (
    <details className="chart-data mt-3 border-t border-border/60 pt-2 text-xs">
      <summary className="w-fit cursor-pointer rounded text-muted-foreground hover:text-foreground">
        查看数据表
      </summary>
      <div className="mt-3 max-h-64 overflow-auto rounded-lg border bg-white">
        <table className="w-full border-collapse text-left text-xs">
          <caption className="sr-only">图表的完整数据，按时间排列</caption>
          <thead className="sticky top-0 bg-slate-50">
            <tr>
              <th scope="col" className="whitespace-nowrap px-3 py-2 font-medium">
                时间
              </th>
              {series.map((item) => (
                <th
                  key={item.name}
                  scope="col"
                  className="whitespace-nowrap px-3 py-2 text-right font-medium"
                >
                  {item.name}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {times.map((ts) => (
              <tr key={ts} className="border-t border-border/50">
                <th
                  scope="row"
                  className="whitespace-nowrap px-3 py-2 font-normal text-muted-foreground"
                >
                  {new Date(ts).toLocaleString("zh-CN", {
                    month: "2-digit",
                    day: "2-digit",
                    hour: "2-digit",
                    minute: "2-digit",
                    hour12: false
                  })}
                </th>
                {values.map((map, index) => (
                  <td
                    key={series[index].name}
                    className="whitespace-nowrap px-3 py-2 text-right tabular-nums"
                  >
                    {map.get(ts) != null ? formatValue(map.get(ts)!) : "—"}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </details>
  );
}
