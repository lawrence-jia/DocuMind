import { useCallback, useEffect, useRef, useState } from "react";

import {
  getDashboardOverview,
  getDashboardPerformance,
  getDashboardTrends,
  type DashboardOverview,
  type DashboardPerformance
} from "@/services/dashboardService";
import {
  EMPTY_TRENDS,
  getTrendGranularity,
  type DashboardTimeWindow,
  type DashboardTrendBundle
} from "./dashboardModel";

export function useDashboardData() {
  const [timeWindow, setTimeWindow] = useState<DashboardTimeWindow>("24h");
  const [overview, setOverview] = useState<DashboardOverview | null>(null);
  const [performance, setPerformance] = useState<DashboardPerformance | null>(null);
  const [trends, setTrends] = useState<DashboardTrendBundle>(EMPTY_TRENDS);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [lastUpdated, setLastUpdated] = useState<number | null>(null);
  const [dataWindow, setDataWindow] = useState<DashboardTimeWindow | null>(null);
  const requestIdRef = useRef(0);

  const loadData = useCallback(async (windowValue: DashboardTimeWindow) => {
    const requestId = ++requestIdRef.current;
    setLoading(true);
    setError(null);
    const granularity = getTrendGranularity(windowValue);

    try {
      const [overviewData, performanceData] = await Promise.all([
        getDashboardOverview(windowValue),
        getDashboardPerformance(windowValue)
      ]);
      if (requestIdRef.current !== requestId) return;
      let nextTrends: DashboardTrendBundle = EMPTY_TRENDS;
      let trendFailed = false;
      try {
        const [sessions, messages, activeUsers, latency, quality] = await Promise.all([
          getDashboardTrends("sessions", windowValue, granularity),
          getDashboardTrends("messages", windowValue, granularity),
          getDashboardTrends("activeUsers", windowValue, granularity),
          getDashboardTrends("avgLatency", windowValue, granularity),
          getDashboardTrends("quality", windowValue, granularity)
        ]);
        if (requestIdRef.current !== requestId) return;
        nextTrends = { sessions, messages, activeUsers, latency, quality };
      } catch (trendError) {
        if (requestIdRef.current !== requestId) return;
        console.error(trendError);
        trendFailed = true;
      }
      if (requestIdRef.current !== requestId) return;
      // Commit a complete window together; never pair a new overview with old trends.
      setOverview(overviewData);
      setPerformance(performanceData);
      setTrends(nextTrends);
      setDataWindow(windowValue);
      setLastUpdated(overviewData.updatedAt ?? null);
      if (trendFailed) setError("趋势数据加载失败");
    } catch (requestError) {
      if (requestIdRef.current !== requestId) return;
      console.error(requestError);
      setError("数据加载失败");
    } finally {
      if (requestIdRef.current === requestId) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadData(timeWindow);
  }, [loadData, timeWindow]);
  const refresh = useCallback(() => loadData(timeWindow), [loadData, timeWindow]);

  return {
    timeWindow,
    setTimeWindow,
    overview,
    performance,
    trends,
    loading,
    error,
    lastUpdated,
    dataWindow,
    refresh
  };
}
