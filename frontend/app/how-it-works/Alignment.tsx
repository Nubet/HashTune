import { useState, type CSSProperties } from "react";
import { duration, timestamp, type Clip } from "./clips";
import styles from "./page.module.css";

const bucketMs = 50;

function Points({ points, span, pair }: { points: number[][]; span: number; pair: number[] }) {
  const dots = points.map(([ms, y]) => `M${ms},${y}h.01`).join("");
  const [a, b] = pair.map((index) => points[index].join(","));
  return (
    <svg aria-hidden="true" viewBox={`0 0 ${span} 1000`} preserveAspectRatio="none">
      <path
        d={dots}
        opacity="0.5"
        strokeWidth="4"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
      <path d={`M${a}L${b}`} strokeWidth="2.5" vectorEffect="non-scaling-stroke" />
      <path
        d={`M${a}h.01M${b}h.01`}
        strokeWidth="10"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
    </svg>
  );
}

export function Alignment({ clip, pair }: { clip: Clip; pair: Clip["pairs"][number] }) {
  const last = clip.votes.length - 1;
  const best = clip.votes.indexOf(Math.max(...clip.votes));
  const [position, setPosition] = useState(best);
  const span = duration + last * bucketMs;
  const start = timestamp(clip.offset + (position - best) * bucketMs);
  const votes = clip.votes[position];
  const aligned = position === best;

  return (
    <div className={styles.alignment}>
      <div className={styles.legend}>
        <span>Library track</span>
        <span>Clip at {start}</span>
      </div>
      <div
        className={styles.track}
        style={{ "--width": `${(duration / span) * 100}%` } as CSSProperties}
      >
        <Points points={clip.library} span={span} pair={pair.track} />
        <div
          className={styles.window}
          style={{ "--left": `${((position * bucketMs) / span) * 100}%` } as CSSProperties}
        >
          <Points points={clip.points} span={duration} pair={pair.sample} />
          <span aria-hidden="true">↔</span>
        </div>
        <input
          type="range"
          min={0}
          max={last}
          value={position}
          aria-label="Move the clip along the song"
          aria-valuetext={`Start at ${start}, ${votes} votes`}
          onChange={(event) => setPosition(event.currentTarget.valueAsNumber)}
          onPointerUp={() => {
            if (Math.abs(position - best) <= 3) setPosition(best);
          }}
        />
      </div>
      <div className={styles.annotation}>
        <span aria-live="polite">
          {votes} {votes === 1 ? "vote" : "votes"} {aligned && "· Best fit"}
        </span>
        <button type="button" onClick={() => setPosition(aligned ? 0 : best)}>
          {aligned ? "Shift clip" : "Line it up"}
        </button>
      </div>
    </div>
  );
}
