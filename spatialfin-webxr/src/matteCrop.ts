export interface NormalizedCropRect {
  left: number;
  top: number;
  right: number;
  bottom: number;
}

export const NO_CROP: NormalizedCropRect = { left: 0, top: 0, right: 0, bottom: 0 };

const CROP_EPSILON = 0.004;
const MAX_SINGLE_EDGE_CROP = 0.45;
const MAX_AXIS_CROP = 0.6;
const MIN_ACTIVE_FRACTION = 1 - MAX_AXIS_CROP;
const MIN_DETECTABLE_BAR_FRACTION = 0.015;
const SYMMETRY_SNAP_TOLERANCE = 0.012;
const BLACK_LUMA_THRESHOLD = 20;
const BLACK_CHANNEL_THRESHOLD = 26;
const BLACK_OUTLIER_LUMA_THRESHOLD = 32;
const BRIGHT_PIXEL_LUMA_THRESHOLD = 36;
const MIN_BRIGHT_PIXEL_RATIO = 0.12;
const BAR_LINE_DARK_RATIO = 0.97;
const BAR_LINE_SOFT_RATIO = 0.99;

export function sanitizeCropRect(crop: NormalizedCropRect): NormalizedCropRect {
  const left = Number.isFinite(crop.left) && crop.left >= CROP_EPSILON ? Math.min(crop.left, MAX_SINGLE_EDGE_CROP) : 0;
  const top = Number.isFinite(crop.top) && crop.top >= CROP_EPSILON ? Math.min(crop.top, MAX_SINGLE_EDGE_CROP) : 0;
  const right = Number.isFinite(crop.right) && crop.right >= CROP_EPSILON ? Math.min(crop.right, MAX_SINGLE_EDGE_CROP) : 0;
  const bottom = Number.isFinite(crop.bottom) && crop.bottom >= CROP_EPSILON ? Math.min(crop.bottom, MAX_SINGLE_EDGE_CROP) : 0;
  if (left + right > MAX_AXIS_CROP || top + bottom > MAX_AXIS_CROP) {
    return NO_CROP;
  }
  if (left === 0 && top === 0 && right === 0 && bottom === 0) {
    return NO_CROP;
  }
  return { left, top, right, bottom };
}

export function isCropActive(crop: NormalizedCropRect): boolean {
  return crop.left >= CROP_EPSILON || crop.top >= CROP_EPSILON || crop.right >= CROP_EPSILON || crop.bottom >= CROP_EPSILON;
}

export function computeWebXrDisplayAspectRatio(
  videoWidth: number,
  videoHeight: number,
  is3DSbs = false,
): number {
  if (!Number.isFinite(videoWidth) || !Number.isFinite(videoHeight) || videoWidth <= 0 || videoHeight <= 0) {
    return 16 / 9;
  }
  let ratio = videoWidth / videoHeight;
  if (is3DSbs && ratio >= 2.6) {
    ratio *= 0.5;
  }
  return Number.isFinite(ratio) && ratio > 0.1 ? ratio : 16 / 9;
}

export function computeCroppedScreenDimensions(
  rawDisplayAspectRatio: number,
  crop: NormalizedCropRect,
  baseWidthMeters = 8,
): { width: number; height: number } {
  const safeRatio = Number.isFinite(rawDisplayAspectRatio) && rawDisplayAspectRatio > 0.1 ? rawDisplayAspectRatio : 16 / 9;
  const uncroppedWidth = baseWidthMeters;
  const uncroppedHeight = baseWidthMeters / safeRatio;
  const clean = sanitizeCropRect(crop);
  if (!isCropActive(clean)) {
    return { width: uncroppedWidth, height: uncroppedHeight };
  }
  const activeW = Math.max(MIN_ACTIVE_FRACTION, Math.min(1, 1 - clean.left - clean.right));
  const activeH = Math.max(MIN_ACTIVE_FRACTION, Math.min(1, 1 - clean.top - clean.bottom));
  const normalize = 1 / Math.max(activeW, activeH);
  return {
    width: uncroppedWidth * activeW * normalize,
    height: uncroppedHeight * activeH * normalize,
  };
}

export function analyzeRgbaFrame(
  rgba: Uint8ClampedArray | Uint8Array,
  width: number,
  height: number,
  is3DSbs = false,
): NormalizedCropRect | null {
  if (width < 32 || height < 32 || rgba.length < width * height * 4) return null;
  const eyeW = is3DSbs ? Math.floor(width / 2) : width;
  const eyeH = height;
  if (eyeW < 24 || eyeH < 24) return null;

  const gridStepX = Math.max(1, Math.floor(eyeW / 40));
  const gridStepY = Math.max(1, Math.floor(eyeH / 30));
  const gyStart = Math.floor(eyeH / 10);
  const gyEnd = eyeH - gyStart;
  const gxStart = Math.floor(eyeW / 10);
  const gxEnd = eyeW - gxStart;
  let total = 0;
  let bright = 0;
  for (let y = gyStart; y < gyEnd; y += gridStepY) {
    const row = y * width;
    for (let x = gxStart; x < gxEnd; x += gridStepX) {
      const idx = (row + x) * 4;
      const luma = (77 * rgba[idx] + 150 * rgba[idx + 1] + 29 * rgba[idx + 2]) >>> 8;
      if (luma > BRIGHT_PIXEL_LUMA_THRESHOLD) bright++;
      total++;
    }
  }
  if (total === 0 || bright / total < MIN_BRIGHT_PIXEL_RATIO) return null;

  const rowXStart = Math.round(eyeW * 0.05);
  const rowXEnd = Math.max(rowXStart + 1, eyeW - Math.round(eyeW * 0.05));
  const maxV = Math.floor(eyeH * MAX_SINGLE_EDGE_CROP);
  const isBlackRow = (y: number): boolean => {
    const step = Math.max(1, Math.floor((rowXEnd - rowXStart) / 120));
    let count = 0;
    let dark = 0;
    let soft = 0;
    const row = y * width;
    for (let x = rowXStart; x < rowXEnd; x += step) {
      const idx = (row + x) * 4;
      const r = rgba[idx];
      const g = rgba[idx + 1];
      const b = rgba[idx + 2];
      const luma = (77 * r + 150 * g + 29 * b) >>> 8;
      const maxCh = r > g ? (r > b ? r : b) : (g > b ? g : b);
      if (luma <= BLACK_LUMA_THRESHOLD && maxCh <= BLACK_CHANNEL_THRESHOLD) dark++;
      if (luma <= BLACK_OUTLIER_LUMA_THRESHOLD) soft++;
      count++;
    }
    return count > 0 && dark / count >= BAR_LINE_DARK_RATIO && soft / count >= BAR_LINE_SOFT_RATIO;
  };

  let topPx = 0;
  while (topPx < maxV && isBlackRow(topPx)) topPx++;
  let bottomPx = 0;
  while (bottomPx < maxV && topPx + bottomPx < eyeH - 16 && isBlackRow(eyeH - 1 - bottomPx)) bottomPx++;

  const activeYStart = topPx;
  const activeYEnd = Math.max(activeYStart + 1, eyeH - bottomPx);
  const activeH = activeYEnd - activeYStart;
  const colYStart = activeYStart + Math.round(activeH * 0.05);
  const colYEnd = Math.max(colYStart + 1, activeYEnd - Math.round(activeH * 0.05));
  const maxH = Math.floor(eyeW * MAX_SINGLE_EDGE_CROP);
  const isBlackCol = (x: number): boolean => {
    const step = Math.max(1, Math.floor((colYEnd - colYStart) / 120));
    let count = 0;
    let dark = 0;
    let soft = 0;
    for (let y = colYStart; y < colYEnd; y += step) {
      const idx = (y * width + x) * 4;
      const r = rgba[idx];
      const g = rgba[idx + 1];
      const b = rgba[idx + 2];
      const luma = (77 * r + 150 * g + 29 * b) >>> 8;
      const maxCh = r > g ? (r > b ? r : b) : (g > b ? g : b);
      if (luma <= BLACK_LUMA_THRESHOLD && maxCh <= BLACK_CHANNEL_THRESHOLD) dark++;
      if (luma <= BLACK_OUTLIER_LUMA_THRESHOLD) soft++;
      count++;
    }
    return count > 0 && dark / count >= BAR_LINE_DARK_RATIO && soft / count >= BAR_LINE_SOFT_RATIO;
  };

  let leftPx = 0;
  while (leftPx < maxH && isBlackCol(leftPx)) leftPx++;
  let rightPx = 0;
  while (rightPx < maxH && leftPx + rightPx < eyeW - 16 && isBlackCol(eyeW - 1 - rightPx)) rightPx++;

  return {
    left: leftPx / eyeW,
    top: topPx / eyeH,
    right: rightPx / eyeW,
    bottom: bottomPx / eyeH,
  };
}

export function aggregateCropMeasurements(
  measurements: NormalizedCropRect[],
  minValidFrames = 3,
): NormalizedCropRect {
  if (measurements.length < minValidFrames) return NO_CROP;
  let left = Math.min(...measurements.map((m) => m.left));
  let top = Math.min(...measurements.map((m) => m.top));
  let right = Math.min(...measurements.map((m) => m.right));
  let bottom = Math.min(...measurements.map((m) => m.bottom));

  if (left < MIN_DETECTABLE_BAR_FRACTION) left = 0;
  if (top < MIN_DETECTABLE_BAR_FRACTION) top = 0;
  if (right < MIN_DETECTABLE_BAR_FRACTION) right = 0;
  if (bottom < MIN_DETECTABLE_BAR_FRACTION) bottom = 0;

  if (top > 0 && bottom > 0 && Math.abs(top - bottom) <= SYMMETRY_SNAP_TOLERANCE) {
    const sym = Math.min(top, bottom);
    top = sym;
    bottom = sym;
  }
  if (left > 0 && right > 0 && Math.abs(left - right) <= SYMMETRY_SNAP_TOLERANCE) {
    const sym = Math.min(left, right);
    left = sym;
    right = sym;
  }

  return sanitizeCropRect({ left, top, right, bottom });
}
