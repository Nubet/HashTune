import { useEffect, useRef, useState, type ReactNode } from "react";
import { duration, type Clip } from "./clips";
import styles from "./page.module.css";

type PlayerProps = { clip: Clip; showCursor: boolean; children: ReactNode };

export function Player({ clip, showCursor, children }: PlayerProps) {
  const audio = useRef<HTMLAudioElement>(null);
  const [time, setTime] = useState(0);
  const [playing, setPlaying] = useState(false);
  const [failed, setFailed] = useState(false);
  const progress = `${(time / duration) * 100}%`;

  useEffect(() => {
    if (!playing) return;
    const element = audio.current!;
    let frame = requestAnimationFrame(tick);
    function tick() {
      setTime(Math.min(duration, element.currentTime * 1000));
      frame = requestAnimationFrame(tick);
    }
    return () => cancelAnimationFrame(frame);
  }, [playing]);

  async function toggle() {
    const element = audio.current!;
    if (!element.paused) return element.pause();
    setFailed(false);
    if (time >= duration) element.currentTime = 0;
    try {
      await element.play();
    } catch (error) {
      if (!(error instanceof DOMException && error.name === "AbortError")) setFailed(true);
    }
  }

  return (
    <>
      <audio
        ref={audio}
        src={`${clip.src}.mp3`}
        preload="metadata"
        onPlaying={() => setPlaying(true)}
        onPause={() => setPlaying(false)}
        onEnded={() => setTime(duration)}
      />
      <div className={styles.stage}>
        {children}
        {showCursor && time > 0 && time < duration && (
          <span className={styles.cursor} style={{ left: progress }} />
        )}
      </div>
      <div className={styles.playback}>
        <button type="button" onClick={toggle} aria-label={playing ? "Pause clip" : "Play clip"}>
          <svg width="20" height="20" fill="currentColor" viewBox="0 0 24 24" aria-hidden="true">
            <path
              d={
                playing
                  ? "M6 4h4v16H6zM14 4h4v16h-4z"
                  : "M6 4a1 1 0 0 1 1.5-.86l13 8a1 1 0 0 1 0 1.72l-13 8A1 1 0 0 1 6 20z"
              }
            />
          </svg>
        </button>
        <span>0:0{Math.floor(time / 1000)}</span>
        <label className={styles.seek}>
          <span style={{ width: progress }} />
          <input
            type="range"
            min={0}
            max={duration}
            step={100}
            value={time}
            aria-label="Seek through the clip"
            aria-valuetext={`${(time / 1000).toFixed(1)} seconds`}
            onChange={(event) => {
              const ms = event.currentTarget.valueAsNumber;
              audio.current!.currentTime = ms / 1000;
              setTime(ms);
            }}
          />
        </label>
        <span>0:05</span>
      </div>
      {failed && <p role="alert">Couldn’t play the clip. Press play to try again.</p>}
    </>
  );
}
