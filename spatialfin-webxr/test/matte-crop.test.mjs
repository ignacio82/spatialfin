import test from 'node:test';
import assert from 'node:assert/strict';
import {
  NO_CROP,
  aggregateCropMeasurements,
  analyzeRgbaFrame,
  computeCroppedScreenDimensions,
  computeWebXrDisplayAspectRatio,
  isCropActive,
} from '../src/matteCrop.ts';

function makeRgbaFrame(width, height, { left = 0, top = 0, right = 0, bottom = 0, barRgb = [0, 0, 0] } = {}) {
  const buf = new Uint8ClampedArray(width * height * 4);
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      const idx = (y * width + x) * 4;
      const inBar = x < left || x >= width - right || y < top || y >= height - bottom;
      buf[idx] = inBar ? barRgb[0] : 140;
      buf[idx + 1] = inBar ? barRgb[1] : 160;
      buf[idx + 2] = inBar ? barRgb[2] : 180;
      buf[idx + 3] = 255;
    }
  }
  return buf;
}

test('computeWebXrDisplayAspectRatio handles 2D non-16:9 and 3D Full-SBS', () => {
  assert.ok(Math.abs(computeWebXrDisplayAspectRatio(3840, 1600) - 2.4) < 1e-4);
  assert.ok(Math.abs(computeWebXrDisplayAspectRatio(1440, 1080) - 4 / 3) < 1e-4);
  assert.ok(Math.abs(computeWebXrDisplayAspectRatio(3840, 1080, true) - 16 / 9) < 1e-4);
  assert.ok(Math.abs(computeWebXrDisplayAspectRatio(1920, 1080, true) - 16 / 9) < 1e-4);
});

test('computeCroppedScreenDimensions preserves exact original pixel aspect ratio', () => {
  const scopeDims = computeCroppedScreenDimensions(16 / 9, { left: 0, top: 0.128, right: 0, bottom: 0.128 }, 8);
  assert.ok(Math.abs(scopeDims.width - 8) < 1e-4);
  assert.ok(Math.abs(scopeDims.width / scopeDims.height - 2.389) < 0.01);

  const pillarDims = computeCroppedScreenDimensions(16 / 9, { left: 0.125, top: 0, right: 0.125, bottom: 0 }, 8);
  assert.ok(Math.abs(pillarDims.width - 6) < 1e-4);
  assert.ok(Math.abs(pillarDims.height - 4.5) < 1e-4);
});

test('analyzeRgbaFrame and aggregateCropMeasurements detect letterbox/pillarbox and protect IMAX scenes', () => {
  const w = 240;
  const h = 135;

  const scope = analyzeRgbaFrame(makeRgbaFrame(w, h, { top: 17, bottom: 17, barRgb: [10, 10, 10] }), w, h);
  assert.ok(scope);
  const aggScope = aggregateCropMeasurements([scope, scope, scope], 3);
  assert.equal(isCropActive(aggScope), true);
  assert.ok(Math.abs(aggScope.top - 17 / 135) < 0.01);
  assert.ok(Math.abs(aggScope.bottom - 17 / 135) < 0.01);

  const fullFrame = analyzeRgbaFrame(makeRgbaFrame(w, h), w, h);
  assert.ok(fullFrame);
  const imaxAgg = aggregateCropMeasurements([scope, fullFrame, scope], 3);
  assert.deepEqual(imaxAgg, NO_CROP);
});
