"use client";

import Image from "next/image";
import Link from "next/link";
import { useState } from "react";
import { ThemeToggle } from "@/components/ThemeToggle";
import { Button } from "@/components/ui";
import { Alignment } from "./Alignment";
import { clips, timestamp, type Clip } from "./clips";
import { Player } from "./Player";
import { Signal } from "./Signal";
import styles from "./page.module.css";

const steps = [
  {
    label: "Clip",
    title: "Start with a clip",
    text: "HashTune listens through your mic or reads an audio file. Play these five seconds. The taller bars are the louder sounds.",
  },
  {
    label: "Map",
    title: "Map the sound",
    text: "Follow the music from left to right. High notes sit at the top, low notes at the bottom. Louder sounds leave a stronger mark.",
  },
  {
    label: "Peaks",
    title: "Find the peaks",
    text: "Some sounds stand out even in a noisy room. HashTune marks each one with a dot showing its pitch and when it played.",
  },
  {
    label: "Pairs",
    title: "Connect the dots",
    text: "Two pitches and the time between them make a clue. Hundreds of these pairs form a fingerprint for your clip.",
  },
  {
    label: "Timing",
    title: "Line up the clip",
    text: "HashTune finds the same pairs in songs from your library. Each pair votes for a start time. Drag the clip to see how many agree.",
  },
  {
    label: "Match",
    title: "Name the song",
    text: "One song stands out because so many pairs agree on the same start time. If too few agree, HashTune reports no match.",
  },
] as const;

export function Walkthrough() {
  const [step, setStep] = useState(0);
  const [clipIndex, setClipIndex] = useState(0);
  const [pairIndex, setPairIndex] = useState(0);
  const clip = clips[clipIndex];
  const pair = clip.pairs[pairIndex];
  const { label: stage, title, text } = steps[step];
  const last = stage === "Match";
  const showSignal = !last && stage !== "Timing";

  function chooseClip(index: number) {
    setClipIndex(index);
    setPairIndex(0);
  }

  function next() {
    if (last) chooseClip(1 - clipIndex);
    setStep(last ? 0 : step + 1);
  }

  return (
    <main lang="en" className={styles.guide}>
      <header className={styles.header}>
        <Link
          href="/"
          prefetch={false}
          className="flex items-center gap-1.5 font-semibold text-ink"
        >
          <img
            src="/hashtune-logo-blue.svg"
            alt=""
            width={36}
            height={36}
            className="app-logo-light"
          />
          <img
            src="/hashtune-logo-white.svg"
            alt=""
            width={36}
            height={36}
            className="app-logo-dark"
          />
          HashTune
        </Link>
        <span className="mx-3 text-muted/50">/</span>
        How it works
        <ThemeToggle className="ml-auto" />
      </header>

      <div className={styles.lesson}>
        <nav className={styles.steps} aria-label="How recognition works">
          {steps.map(({ label }, index) => (
            <button
              type="button"
              key={label}
              onClick={() => setStep(index)}
              aria-label={`Step ${index + 1} of ${steps.length}, ${label}`}
              aria-current={index === step ? "step" : undefined}
            >
              {label}
            </button>
          ))}
        </nav>

        <div className={styles.intro} aria-live="polite" aria-atomic="true">
          <h1>{title}</h1>
          <p>{text}</p>
        </div>

        <Player key={clip.src} clip={clip} showCursor={showSignal}>
          {showSignal && (
            <Signal
              clip={clip}
              stage={stage}
              pair={pair.sample}
              onNextPair={() => setPairIndex((pairIndex + 1) % clip.pairs.length)}
            />
          )}
          {stage === "Timing" && <Alignment clip={clip} pair={pair} />}
          {last && <Result clip={clip} other={clips[1 - clipIndex]} />}
        </Player>

        <div className={styles.navigation}>
          <div className={styles.samples} role="group" aria-label="Audio sample">
            {["Clip A", "Clip B"].map((label, index) => (
              <button
                type="button"
                key={label}
                onClick={() => chooseClip(index)}
                aria-pressed={index === clipIndex}
              >
                {label}
              </button>
            ))}
          </div>
          <Button variant="ghost" onClick={() => setStep(step - 1)} disabled={step === 0}>
            Back
          </Button>
          <Button variant="primary" onClick={next}>
            {last ? "Next clip" : "Next"}
            <span aria-hidden="true">{last ? "↻" : "→"}</span>
          </Button>
        </div>
      </div>
    </main>
  );
}

function Result({ clip, other }: { clip: Clip; other: Clip }) {
  const votes = Math.max(...clip.votes);
  return (
    <div className={styles.result}>
      <Image src={clip.cover} width={180} height={180} alt="" />
      <div>
        <h2>{clip.title}</h2>
        <p>
          {clip.artist} · Matched at {timestamp(clip.offset)}
        </p>
        <div
          className={styles.comparison}
          role="group"
          aria-label="Votes for the most likely start time"
        >
          <span>{clip.artist}</span>
          <meter aria-label={`Votes for ${clip.title}`} min={0} max={votes} value={votes} />
          {votes} votes
          <span>{other.artist}</span>
          <meter
            aria-label={`Votes for ${other.title}`}
            min={0}
            max={votes}
            value={clip.otherVotes}
          />
          {clip.otherVotes} votes
        </div>
      </div>
    </div>
  );
}
