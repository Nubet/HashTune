import { useState } from "react";
import { duration, type Clip } from "./clips";
import styles from "./page.module.css";

function point([ms, y]: number[]) {
  return `${(ms / duration) * 1000},${y}`;
}

type SignalProps = {
  clip: Clip;
  stage: "Clip" | "Map" | "Peaks" | "Pairs";
  pair: number[];
  onNextPair: () => void;
};

export function Signal({ clip, stage, pair, onNextPair }: SignalProps) {
  const [mapVisible, setMapVisible] = useState(true);
  const [a, b] = pair;
  const start = clip.points[a];
  const end = clip.points[b];
  const gap = ((end[0] - start[0]) / 1000).toFixed(2);
  const bars = clip.wave.map((height, i) => `M${i + 0.5} ${100 - height}v${2 * height}`);
  const dots = clip.points.map((p) => `M${point(p)}h.01`);
  const links = clip.links.map(([i, j]) => `M${point(clip.points[i])}L${point(clip.points[j])}`);

  return (
    <div className={styles.signal}>
      <div className={styles.plot} aria-hidden="true">
        <svg
          className={styles.wave}
          viewBox={`0 0 ${bars.length} 200`}
          preserveAspectRatio="none"
          style={{ transform: stage === "Clip" ? "scaleY(1)" : "scaleY(0)" }}
        >
          <path d={bars.join("")} strokeWidth=".58" strokeLinecap="round" />
        </svg>
        <div
          className={styles.map}
          style={{
            maskImage: `url(${clip.src}.webp)`,
            opacity: stage === "Map" ? 1 : stage === "Peaks" && mapVisible ? 0.42 : 0,
          }}
        />
        {stage === "Map" && (
          <div className={styles.pitch}>
            <span>High</span>
            <span>Low</span>
          </div>
        )}
        <svg viewBox="0 0 1000 1000" preserveAspectRatio="none">
          <path
            d={links.join("")}
            opacity={stage === "Pairs" ? 0.32 : 0}
            vectorEffect="non-scaling-stroke"
          />
          <path
            d={dots.join("")}
            opacity={stage === "Peaks" ? 1 : stage === "Pairs" ? 0.6 : 0}
            vectorEffect="non-scaling-stroke"
            strokeWidth="5"
            strokeLinecap="round"
          />
          {stage === "Pairs" && (
            <g key={a} className={styles.pair}>
              <path
                d={`M${point(start)}L${point(end)}`}
                vectorEffect="non-scaling-stroke"
                strokeWidth="2.5"
                pathLength="1"
              />
              <path
                d={`M${point(start)}h.01M${point(end)}h.01`}
                vectorEffect="non-scaling-stroke"
                strokeWidth="11"
                strokeLinecap="round"
              />
              <path
                d={`M${point(start)}V860M${point(end)}V860`}
                vectorEffect="non-scaling-stroke"
                strokeDasharray="3 3"
              />
              <path
                d={`M${(start[0] / duration) * 1000},860H${(end[0] / duration) * 1000}`}
                vectorEffect="non-scaling-stroke"
                strokeWidth="2"
              />
            </g>
          )}
        </svg>
        {stage === "Pairs" && (
          <span
            className={styles.gap}
            style={{ left: `${((start[0] + end[0]) / (2 * duration)) * 100}%` }}
          >
            {gap} s
          </span>
        )}
      </div>
      <div className={styles.axis}>
        {[0, 1, 2, 3, 4, 5].map((second) => (
          <span key={second}>{second}s</span>
        ))}
      </div>
      <div className={styles.annotation}>
        {stage === "Peaks" && (
          <>
            <span>{clip.points.length} peaks</span>
            <button type="button" onClick={() => setMapVisible(!mapVisible)}>
              {mapVisible ? "Hide map" : "Show map"}
            </button>
          </>
        )}
        {stage === "Pairs" && (
          <>
            <span aria-live="polite">
              {clip.pairCount} pairs in this clip
              <span className="sr-only">. Selected pair is {gap} seconds apart.</span>
            </span>
            <button type="button" onClick={onNextPair}>
              Another pair
            </button>
          </>
        )}
      </div>
    </div>
  );
}
