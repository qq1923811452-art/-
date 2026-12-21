import fs from 'node:fs';

const check = condition => { if (!condition) throw new Error('Verification rejected'); };

export function readFile(file, limit) {
  const st = fs.lstatSync(file);
  check(st.isFile() && st.nlink === 1 && st.size <= limit);
  const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
  try {
    const opened = fs.fstatSync(fd);
    check(opened.dev === st.dev && opened.ino === st.ino && opened.size === st.size && opened.isFile());
    const buf = Buffer.alloc(st.size + 1);
    let n = 0;
    while (n < buf.length) {
      const count = fs.readSync(fd, buf, n, buf.length - n, null);
      if (!count) break;
      n += count;
    }
    check(n === st.size);
    return buf.subarray(0,n);
  } finally { fs.closeSync(fd); }
}
