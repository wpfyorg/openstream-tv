import test from "node:test";
import assert from "node:assert/strict";
import { channelVisibility } from "./channelAvailability.js";

test("only an explicit All choice survives a reload; other values use the server default", () => {
  let stored = "bad";
  const storage = () => ({ getItem: () => stored, setItem: (_, v) => { stored = v; } });
  const first = channelVisibility(storage);
  assert.equal(first.path(), "/api/channels");
  first.set("all");
  assert.equal(channelVisibility(storage).path(), "/api/channels?availability=all");
  first.set("available");
  assert.equal(channelVisibility(storage).get(), "available");
});

test("a tab still switches views when browser storage is unavailable", () => {
  const pref = channelVisibility(() => { throw Error("unavailable"); });
  pref.set("all");
  assert.equal(pref.get(), "all");
});
