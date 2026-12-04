WITH thread_slice AS (
  SELECT s.ts, s.dur, s.name, t.name AS thread, t.upid
  FROM slice s JOIN thread_track tr ON s.track_id = tr.id
    JOIN thread t ON t.utid = tr.utid
  WHERE s.dur > 0
), markers AS (
  SELECT * FROM thread_slice WHERE name GLOB 'CP_QA_*'
)
SELECT m.name AS scenario, s.thread, s.name, count(*) AS slices,
       sum(min(s.ts+s.dur,m.ts+m.dur)-max(s.ts,m.ts)) AS overlapping_ns
FROM markers m JOIN thread_slice s ON m.upid = s.upid
  AND s.ts < m.ts+m.dur AND m.ts < s.ts+s.dur
WHERE s.name GLOB '*AtlasText*' OR s.name GLOB '*Vertices*' OR s.name GLOB '*[Tt]exture*'
   OR s.name GLOB 'Record View#draw*' OR s.name GLOB '*flush*'
GROUP BY m.name, s.thread, s.name ORDER BY m.name, s.thread, s.name
