import fs from 'node:fs';

const check = condition => { if (!condition) throw new Error('Verification rejected'); };

export function readFile(file, limit) {
  const st = fs.lstatSync(file,{bigint:true});
  check(Number.isSafeInteger(limit) && st.isFile() && st.nlink === 1n && st.size <= limit);
  const size = Number(st.size);
  const same = other => other.isFile() && other.nlink === 1n && other.dev === st.dev &&
    other.ino === st.ino && other.size === st.size && other.mtimeNs === st.mtimeNs &&
    other.ctimeNs === st.ctimeNs;
  const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
  try {
    check(same(fs.fstatSync(fd,{bigint:true})));
    const buf = Buffer.alloc(size + 1);
    let n = 0;
    while (n < buf.length) {
      const count = fs.readSync(fd, buf, n, buf.length - n, null);
      if (!count) break;
      n += count;
    }
    check(n === size && same(fs.fstatSync(fd,{bigint:true})) && same(fs.lstatSync(file,{bigint:true})));
    return buf.subarray(0,n);
  } finally { fs.closeSync(fd); }
}
