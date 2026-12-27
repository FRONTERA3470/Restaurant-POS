/* Compact offline QR Code SVG renderer (Version 1-8 Byte Mode, ECC L)
 * Zero external CDN required so table/cabin & UPI payment QR codes always work offline. */
(function (global) {
  const EXP = new Uint8Array(512), LOG = new Uint8Array(256);
  let x = 1;
  for (let i = 0; i < 255; i++) {
    EXP[i] = x; LOG[x] = i;
    x <<= 1; if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i++) EXP[i] = EXP[i - 255];

  function gfMul(a, b) { return a && b ? EXP[LOG[a] + LOG[b]] : 0; }
  function polyMul(p, q) {
    const r = new Uint8Array(p.length + q.length - 1);
    for (let i = 0; i < p.length; i++)
      for (let j = 0; j < q.length; j++) r[i + j] ^= gfMul(p[i], q[j]);
    return r;
  }
  function rsGenPoly(ecCount) {
    let g = new Uint8Array([1]);
    for (let i = 0; i < ecCount; i++) g = polyMul(g, new Uint8Array([1, EXP[i]]));
    return g;
  }
  function rsEncode(data, ecCount) {
    const gen = rsGenPoly(ecCount);
    const res = new Uint8Array(data.length + ecCount);
    res.set(data, 0);
    for (let i = 0; i < data.length; i++) {
      const f = res[i];
      if (f !== 0) for (let j = 0; j < gen.length; j++) res[i + j] ^= gfMul(gen[j], f);
    }
    return res.slice(data.length);
  }

  // ISO/IEC 18004 Versions 1..8 (ECC L, up to 192 UTF-8 bytes)
  const VERSIONS = [
    null,
    { v: 1, size: 21, dataBytes: 19,  ecBytes: 7,  blocks: 1, align: [] },
    { v: 2, size: 25, dataBytes: 34,  ecBytes: 10, blocks: 1, align: [6, 18] },
    { v: 3, size: 29, dataBytes: 55,  ecBytes: 15, blocks: 1, align: [6, 22] },
    { v: 4, size: 33, dataBytes: 80,  ecBytes: 20, blocks: 1, align: [6, 26] },
    { v: 5, size: 37, dataBytes: 108, ecBytes: 26, blocks: 1, align: [6, 30] },
    { v: 6, size: 41, dataBytes: 136, ecBytes: 18, blocks: 2, align: [6, 34] },
    { v: 7, size: 45, dataBytes: 156, ecBytes: 20, blocks: 2, align: [6, 22, 38] },
    { v: 8, size: 49, dataBytes: 194, ecBytes: 24, blocks: 2, align: [6, 24, 42] },
  ];
  const FORMAT_INFO = [0x77c4, 0x72f3, 0x7daa, 0x789d, 0x662f, 0x6318, 0x6c41, 0x6976];
  const VERSION_INFO = [0, 0, 0, 0, 0, 0, 0, 0x07c94, 0x085bc];

  function encodeMatrix(text) {
    const bytes = new TextEncoder().encode(text);
    const spec = VERSIONS.find(s => s && bytes.length + 2 <= s.dataBytes);
    if (!spec) throw new Error('QR payload too long');

    const bits = [];
    const pushBits = (val, len) => { for (let i = len - 1; i >= 0; i--) bits.push((val >> i) & 1); };
    pushBits(0b0100, 4);
    pushBits(bytes.length, 8);
    bytes.forEach(b => pushBits(b, 8));
    pushBits(0, Math.min(4, spec.dataBytes * 8 - bits.length));
    while (bits.length % 8 !== 0) bits.push(0);
    const cw = [];
    for (let i = 0; i < bits.length; i += 8) {
      let b = 0; for (let j = 0; j < 8; j++) b = (b << 1) | bits[i + j];
      cw.push(b);
    }
    const pads = [0xec, 0x11];
    while (cw.length < spec.dataBytes) cw.push(pads[cw.length % 2]);

    const perBlock = spec.dataBytes / spec.blocks;
    const dataBlocks = [], ecBlocks = [];
    for (let i = 0; i < spec.blocks; i++) {
      const blk = new Uint8Array(cw.slice(i * perBlock, (i + 1) * perBlock));
      dataBlocks.push(blk);
      ecBlocks.push(rsEncode(blk, spec.ecBytes));
    }
    const stream = [];
    for (let i = 0; i < perBlock; i++) dataBlocks.forEach(b => stream.push(b[i]));
    for (let i = 0; i < spec.ecBytes; i++) ecBlocks.forEach(b => stream.push(b[i]));

    const N = spec.size;
    const mat = Array.from({ length: N }, () => new Int8Array(N).fill(-1));
    const isFunc = Array.from({ length: N }, () => new Uint8Array(N));
    const setMod = (r, c, v, f = true) => { mat[r][c] = v ? 1 : 0; if (f) isFunc[r][c] = 1; };

    function finder(r, c) {
      for (let dr = -1; dr <= 7; dr++) for (let dc = -1; dc <= 7; dc++) {
        const rr = r + dr, cc = c + dc;
        if (rr < 0 || rr >= N || cc < 0 || cc >= N) continue;
        const on = (dr >= 0 && dr <= 6 && (dc === 0 || dc === 6)) ||
                   (dc >= 0 && dc <= 6 && (dr === 0 || dr === 6)) ||
                   (dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4);
        setMod(rr, cc, on, true);
      }
    }
    finder(0, 0); finder(0, N - 7); finder(N - 7, 0);
    for (let i = 8; i < N - 8; i++) { setMod(6, i, i % 2 === 0, true); setMod(i, 6, i % 2 === 0, true); }
    if (spec.align.length >= 2) {
      for (const ar of spec.align) for (const ac of spec.align) {
        if ((ar === 6 && ac === 6) || (ar === 6 && ac === N - 7) || (ar === N - 7 && ac === 6)) continue;
        for (let dr = -2; dr <= 2; dr++) for (let dc = -2; dc <= 2; dc++)
          setMod(ar + dr, ac + dc, Math.max(Math.abs(dr), Math.abs(dc)) !== 1, true);
      }
    }
    setMod(N - 8, 8, 1, true);
    for (let i = 0; i < 9; i++) {
      if (!isFunc[8][i]) setMod(8, i, 0, true);
      if (!isFunc[i][8]) setMod(i, 8, 0, true);
    }
    for (let i = 0; i < 8; i++) { setMod(8, N - 1 - i, 0, true); setMod(N - 1 - i, 8, 0, true); }

    if (spec.v >= 7) {
      const vi = VERSION_INFO[spec.v];
      for (let i = 0; i < 18; i++) {
        const bit = (vi >> i) & 1;
        const a = N - 11 + (i % 3);
        const b = Math.floor(i / 3);
        setMod(b, a, bit, true);
        setMod(a, b, bit, true);
      }
    }

    let bitIdx = 0;
    const totalBits = stream.length * 8;
    let up = true;
    for (let right = N - 1; right >= 1; right -= 2) {
      if (right === 6) right = 5;
      for (let i = 0; i < N; i++) {
        const r = up ? N - 1 - i : i;
        for (let j = 0; j < 2; j++) {
          const c = right - j;
          if (isFunc[r][c]) continue;
          const bit = bitIdx < totalBits ? ((stream[bitIdx >> 3] >> (7 - (bitIdx & 7))) & 1) : 0;
          bitIdx++;
          mat[r][c] = bit;
        }
      }
      up = !up;
    }

    const mask = 0;
    for (let r = 0; r < N; r++) for (let c = 0; c < N; c++)
      if (!isFunc[r][c] && ((r + c) % 2 === 0)) mat[r][c] ^= 1;

    const fmt = FORMAT_INFO[mask];
    const bitAt = i => (fmt >> i) & 1;
    for (let i = 0; i <= 5; i++) mat[8][i] = bitAt(14 - i);
    mat[8][7] = bitAt(8); mat[8][8] = bitAt(7); mat[7][8] = bitAt(6);
    for (let i = 0; i <= 5; i++) mat[5 - i][8] = bitAt(i);
    for (let i = 0; i <= 7; i++) mat[8][N - 1 - i] = bitAt(i);
    for (let i = 0; i <= 6; i++) mat[N - 1 - i][8] = bitAt(14 - i);

    return mat;
  }

  function toSvg(text, size = 180, fg = '#0e0d0c', bg = '#ffffff') {
    const mat = encodeMatrix(text);
    const N = mat.length;
    const quiet = 4;
    const total = N + quiet * 2;
    let paths = '';
    for (let r = 0; r < N; r++)
      for (let c = 0; c < N; c++)
        if (mat[r][c] === 1) paths += `M${c + quiet},${r + quiet}h1v1h-1z`;
    return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${total} ${total}" width="${size}" height="${size}" role="img" aria-label="QR Code"><rect width="${total}" height="${total}" fill="${bg}"/><path d="${paths}" fill="${fg}"/></svg>`;
  }

  global.BMQR = { toSvg };
})(window);
