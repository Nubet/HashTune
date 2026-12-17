import analysis from "./clips.json";

// Measurements from the spectral engine. Points store time in milliseconds
// and pitch position on the matching sound map (0 at the top, 1000 at the bottom).
// Each example pair indexes the same two peaks in the sample and library track.
// The library view extends two seconds either side of the winning alignment.
export const clips = [
  {
    ...analysis[0],
    src: "/how-it-works/clip-a",
    title: "Brother Louie",
    artist: "Modern Talking",
    cover: "/landing-covers/05.jpg",
  },
  {
    ...analysis[1],
    src: "/how-it-works/clip-b",
    title: "Chiquitita",
    artist: "ABBA",
    cover: "/landing-covers/09.jpg",
  },
];

export type Clip = (typeof clips)[number];
export const duration = 5000;

export function timestamp(ms: number) {
  const minutes = Math.floor(ms / 60000);
  const seconds = ((ms % 60000) / 1000).toFixed(2).padStart(5, "0");
  return `${minutes}:${seconds}`;
}
