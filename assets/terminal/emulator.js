(function (root) {
  'use strict';

  var A_BOLD = 1, A_DIM = 2, A_ITALIC = 4, A_UNDERLINE = 8, A_BLINK = 16, A_INVERSE = 32, A_HIDDEN = 64, A_STRIKE = 128;
  var DEFAULT = -1;
  var RGB_FLAG = 0x1000000;

  function blankCell(fg, bg) {
    return { c: ' ', fg: DEFAULT, bg: bg === undefined ? DEFAULT : bg, a: 0 };
  }

  function Emulator(cols, rows, handlers) {
    this.handlers = handlers || {};
    this.scrollbackLimit = 5000;
    this.cols = cols;
    this.rows = rows;
    this.scrollback = [];
    this.reset();
  }

  Emulator.prototype.emit = function (name, a, b) {
    var h = this.handlers[name];
    if (h) h(a, b);
  };

  Emulator.prototype.makeRow = function () {
    var row = new Array(this.cols);
    for (var i = 0; i < this.cols; i++) row[i] = blankCell();
    return row;
  };

  Emulator.prototype.makeScreen = function () {
    var s = [];
    for (var i = 0; i < this.rows; i++) s.push(this.makeRow());
    return s;
  };

  Emulator.prototype.reset = function () {
    this.screen = this.makeScreen();
    this.altScreen = null;
    this.inAlt = false;
    this.x = 0;
    this.y = 0;
    this.pendingWrap = false;
    this.fg = DEFAULT;
    this.bg = DEFAULT;
    this.attr = 0;
    this.top = 0;
    this.bottom = this.rows - 1;
    this.saved = null;
    this.tabs = {};
    for (var i = 8; i < this.cols; i += 8) this.tabs[i] = true;
    this.autowrap = true;
    this.originMode = false;
    this.insertMode = false;
    this.cursorVisible = true;
    this.appCursorKeys = false;
    this.bracketedPaste = false;
    this.state = 0;
    this.params = '';
    this.osc = '';
    this.lastChar = ' ';
    this.dirty = true;
  };

  Emulator.prototype.resize = function (cols, rows) {
    if (cols < 2) cols = 2;
    if (rows < 1) rows = 1;
    if (cols === this.cols && rows === this.rows) return;
    var self = this;
    function fit(screen, keepBottom) {
      var out = screen;
      if (rows < out.length) {
        var drop = out.length - rows;
        if (keepBottom) {
          var cut = Math.min(drop, Math.max(0, self.y - (rows - 1)));
          for (var i = 0; i < cut; i++) {
            if (!self.inAlt) self.pushScrollback(out[0]);
            out.shift();
          }
          out.length = Math.min(out.length, rows);
        } else {
          out.length = rows;
        }
      }
      while (out.length < rows) out.push(self.makeRowOf(cols));
      for (var r = 0; r < out.length; r++) {
        var row = out[r];
        if (row.length > cols) row.length = cols;
        while (row.length < cols) row.push(blankCell());
      }
      return out;
    }
    var oldRows = this.rows;
    this.cols = cols;
    this.rows = rows;
    this.screen = fit(this.screen, !this.inAlt);
    if (this.altScreen) this.altScreen = fit(this.altScreen, false);
    if (this.rows < oldRows && !this.inAlt) {
      this.y = Math.max(0, Math.min(this.y - Math.max(0, oldRows - rows), rows - 1));
    }
    this.x = Math.min(this.x, cols - 1);
    this.y = Math.min(this.y, rows - 1);
    this.top = 0;
    this.bottom = rows - 1;
    this.pendingWrap = false;
    this.tabs = {};
    for (var i = 8; i < cols; i += 8) this.tabs[i] = true;
    this.dirty = true;
  };

  Emulator.prototype.makeRowOf = function (cols) {
    var row = new Array(cols);
    for (var i = 0; i < cols; i++) row[i] = blankCell();
    return row;
  };

  Emulator.prototype.pushScrollback = function (row) {
    this.scrollback.push(row.slice());
    if (this.scrollback.length > this.scrollbackLimit) this.scrollback.shift();
  };

  Emulator.prototype.eraseCell = function () {
    return { c: ' ', fg: DEFAULT, bg: this.bg, a: 0 };
  };

  Emulator.prototype.scrollUp = function (n) {
    var h = this.bottom - this.top + 1;
    if (n > h) n = h;
    for (var i = 0; i < n; i++) {
      var removed = this.screen.splice(this.top, 1)[0];
      if (!this.inAlt && this.top === 0 && this.bottom === this.rows - 1) this.pushScrollback(removed);
      var row = new Array(this.cols);
      for (var c = 0; c < this.cols; c++) row[c] = this.eraseCell();
      this.screen.splice(this.bottom, 0, row);
    }
    this.dirty = true;
  };

  Emulator.prototype.scrollDown = function (n) {
    var h = this.bottom - this.top + 1;
    if (n > h) n = h;
    for (var i = 0; i < n; i++) {
      this.screen.splice(this.bottom, 1);
      var row = new Array(this.cols);
      for (var c = 0; c < this.cols; c++) row[c] = this.eraseCell();
      this.screen.splice(this.top, 0, row);
    }
    this.dirty = true;
  };

  Emulator.prototype.lineFeed = function () {
    if (this.y === this.bottom) {
      this.scrollUp(1);
    } else if (this.y < this.rows - 1) {
      this.y++;
    }
  };

  Emulator.prototype.reverseIndex = function () {
    if (this.y === this.top) {
      this.scrollDown(1);
    } else if (this.y > 0) {
      this.y--;
    }
  };

  Emulator.prototype.putChar = function (ch) {
    if (this.pendingWrap) {
      if (this.autowrap) {
        this.x = 0;
        this.lineFeed();
      }
      this.pendingWrap = false;
    }
    var row = this.screen[this.y];
    if (this.insertMode) {
      row.splice(this.x, 0, { c: ch, fg: this.fg, bg: this.bg, a: this.attr });
      row.length = this.cols;
    } else {
      row[this.x] = { c: ch, fg: this.fg, bg: this.bg, a: this.attr };
    }
    this.lastChar = ch;
    if (this.x === this.cols - 1) {
      this.pendingWrap = true;
    } else {
      this.x++;
    }
    this.dirty = true;
  };

  Emulator.prototype.write = function (text) {
    for (var i = 0; i < text.length; i++) {
      var code = text.charCodeAt(i);
      var ch = text.charAt(i);
      if (code >= 0xd800 && code < 0xdc00 && i + 1 < text.length) {
        ch = text.substr(i, 2);
        i++;
        code = 0x10000;
      }
      this.feed(ch, code);
    }
  };

  Emulator.prototype.feed = function (ch, code) {
    switch (this.state) {
      case 0:
        this.ground(ch, code);
        return;
      case 1:
        this.escape(ch, code);
        return;
      case 2:
        this.csi(ch, code);
        return;
      case 3:
        if (code === 7) {
          this.endOsc();
        } else if (code === 0x1b) {
          this.state = 4;
        } else if (code === 0x9c) {
          this.endOsc();
        } else if (code === 0x18 || code === 0x1a) {
          this.state = 0;
        } else {
          this.osc += ch;
          if (this.osc.length > 4096) this.state = 0;
        }
        return;
      case 4:
        if (ch === '\\') {
          this.endOsc();
        } else {
          this.state = 0;
          this.escape(ch, code);
        }
        return;
      case 5:
        this.state = 0;
        return;
      case 6:
        if (code === 0x1b) {
          this.state = 7;
        } else if (code === 7) {
          this.state = 0;
        }
        return;
      case 7:
        this.state = ch === '\\' ? 0 : 6;
        return;
    }
  };

  Emulator.prototype.endOsc = function () {
    this.state = 0;
    var sep = this.osc.indexOf(';');
    if (sep > 0) {
      var id = this.osc.substring(0, sep);
      if (id === '0' || id === '2') this.emit('title', this.osc.substring(sep + 1));
    }
    this.osc = '';
  };

  Emulator.prototype.ground = function (ch, code) {
    if (code < 0x20) {
      switch (code) {
        case 0x07:
          this.emit('bell');
          break;
        case 0x08:
          if (this.x > 0) this.x--;
          this.pendingWrap = false;
          break;
        case 0x09:
          this.pendingWrap = false;
          var x = this.x + 1;
          while (x < this.cols - 1 && !this.tabs[x]) x++;
          this.x = Math.min(x, this.cols - 1);
          break;
        case 0x0a:
        case 0x0b:
        case 0x0c:
          this.lineFeed();
          this.pendingWrap = false;
          break;
        case 0x0d:
          this.x = 0;
          this.pendingWrap = false;
          break;
        case 0x1b:
          this.state = 1;
          this.params = '';
          break;
      }
      return;
    }
    if (code === 0x7f) return;
    this.putChar(ch);
  };

  Emulator.prototype.escape = function (ch, code) {
    this.state = 0;
    switch (ch) {
      case '[':
        this.state = 2;
        this.params = '';
        return;
      case ']':
        this.state = 3;
        this.osc = '';
        return;
      case 'P':
      case '_':
      case '^':
      case 'X':
        this.state = 6;
        return;
      case '(':
      case ')':
      case '*':
      case '+':
      case '#':
      case '%':
        this.state = 5;
        return;
      case '7':
        this.saveCursor();
        return;
      case '8':
        this.restoreCursor();
        return;
      case 'D':
        this.lineFeed();
        return;
      case 'E':
        this.x = 0;
        this.lineFeed();
        return;
      case 'M':
        this.reverseIndex();
        return;
      case 'H':
        this.tabs[this.x] = true;
        return;
      case 'c':
        this.reset();
        return;
      case '=':
      case '>':
        return;
    }
    if (code === 0x1b) this.state = 1;
  };

  Emulator.prototype.saveCursor = function () {
    this.saved = { x: this.x, y: this.y, fg: this.fg, bg: this.bg, attr: this.attr, wrap: this.pendingWrap, origin: this.originMode };
  };

  Emulator.prototype.restoreCursor = function () {
    var s = this.saved;
    if (!s) {
      this.x = 0;
      this.y = 0;
      return;
    }
    this.x = Math.min(s.x, this.cols - 1);
    this.y = Math.min(s.y, this.rows - 1);
    this.fg = s.fg;
    this.bg = s.bg;
    this.attr = s.attr;
    this.pendingWrap = s.wrap;
    this.originMode = s.origin;
  };

  Emulator.prototype.csi = function (ch, code) {
    if (code >= 0x40 && code <= 0x7e) {
      this.state = 0;
      this.dispatchCsi(ch, this.params);
      return;
    }
    if (code === 0x1b) {
      this.state = 1;
      return;
    }
    if (code === 0x18 || code === 0x1a) {
      this.state = 0;
      return;
    }
    if (code >= 0x20) {
      this.params += ch;
      if (this.params.length > 256) this.state = 0;
    }
  };

  function parseParams(s) {
    var prefix = '';
    var m = /^[?<=>]/.exec(s);
    if (m) {
      prefix = m[0];
      s = s.substring(1);
    }
    var inter = '';
    var im = /[ -\/]+$/.exec(s);
    if (im) {
      inter = im[0];
      s = s.substring(0, s.length - inter.length);
    }
    var list = [];
    if (s.length) {
      var parts = s.split(/[;:]/);
      for (var i = 0; i < parts.length; i++) list.push(parts[i] === '' ? 0 : parseInt(parts[i], 10) || 0);
    }
    return { prefix: prefix, inter: inter, list: list, raw: s };
  }

  Emulator.prototype.moveTo = function (row, col) {
    var minY = this.originMode ? this.top : 0;
    var maxY = this.originMode ? this.bottom : this.rows - 1;
    this.y = Math.max(minY, Math.min(maxY, (this.originMode ? this.top : 0) + row));
    this.x = Math.max(0, Math.min(this.cols - 1, col));
    this.pendingWrap = false;
  };

  Emulator.prototype.eraseRange = function (row, from, to) {
    var r = this.screen[row];
    for (var i = from; i < to && i < this.cols; i++) r[i] = this.eraseCell();
    this.dirty = true;
  };

  Emulator.prototype.dispatchCsi = function (final, paramString) {
    var p = parseParams(paramString);
    var l = p.list;
    var n = l.length ? l[0] : 0;
    var one = n > 0 ? n : 1;
    this.dirty = true;
    if (p.prefix === '?') {
      if (final === 'h' || final === 'l') {
        for (var i = 0; i < l.length; i++) this.privateMode(l[i], final === 'h');
      }
      return;
    }
    if (p.prefix === '>') {
      if (final === 'c') this.emit('data', '\x1b[>0;0;0c');
      return;
    }
    if (p.prefix !== '' || p.inter !== '') return;
    switch (final) {
      case 'A':
        this.y = Math.max(this.originMode ? this.top : 0, this.y - one);
        this.pendingWrap = false;
        break;
      case 'B':
      case 'e':
        this.y = Math.min(this.originMode ? this.bottom : this.rows - 1, this.y + one);
        this.pendingWrap = false;
        break;
      case 'C':
      case 'a':
        this.x = Math.min(this.cols - 1, this.x + one);
        this.pendingWrap = false;
        break;
      case 'D':
        this.x = Math.max(0, this.x - one);
        this.pendingWrap = false;
        break;
      case 'E':
        this.y = Math.min(this.rows - 1, this.y + one);
        this.x = 0;
        this.pendingWrap = false;
        break;
      case 'F':
        this.y = Math.max(0, this.y - one);
        this.x = 0;
        this.pendingWrap = false;
        break;
      case 'G':
      case '`':
        this.x = Math.max(0, Math.min(this.cols - 1, one - 1));
        this.pendingWrap = false;
        break;
      case 'H':
      case 'f':
        this.moveTo((l[0] || 1) - 1, (l[1] || 1) - 1);
        break;
      case 'd':
        this.moveTo(one - 1, this.x);
        break;
      case 'J':
        this.eraseDisplay(n);
        break;
      case 'K':
        if (n === 0) this.eraseRange(this.y, this.x, this.cols);
        else if (n === 1) this.eraseRange(this.y, 0, this.x + 1);
        else if (n === 2) this.eraseRange(this.y, 0, this.cols);
        break;
      case 'L':
        if (this.y >= this.top && this.y <= this.bottom) {
          var saveTop = this.top;
          this.top = this.y;
          this.scrollDown(one);
          this.top = saveTop;
          this.x = 0;
        }
        break;
      case 'M':
        if (this.y >= this.top && this.y <= this.bottom) {
          var saveTop2 = this.top;
          this.top = this.y;
          this.scrollUp(one);
          this.top = saveTop2;
          this.x = 0;
        }
        break;
      case '@':
        var row = this.screen[this.y];
        for (var a = 0; a < one && a < this.cols; a++) row.splice(this.x, 0, this.eraseCell());
        row.length = this.cols;
        break;
      case 'P':
        var row2 = this.screen[this.y];
        row2.splice(this.x, Math.min(one, this.cols - this.x));
        while (row2.length < this.cols) row2.push(this.eraseCell());
        break;
      case 'X':
        this.eraseRange(this.y, this.x, this.x + one);
        break;
      case 'S':
        this.scrollUp(one);
        break;
      case 'T':
        this.scrollDown(one);
        break;
      case 'b':
        for (var k = 0; k < one; k++) this.putChar(this.lastChar);
        break;
      case 'g':
        if (n === 0) delete this.tabs[this.x];
        else if (n === 3) this.tabs = {};
        break;
      case 'm':
        this.sgr(l);
        break;
      case 'h':
      case 'l':
        for (var j = 0; j < l.length; j++) {
          if (l[j] === 4) this.insertMode = final === 'h';
        }
        break;
      case 'n':
        if (n === 5) this.emit('data', '\x1b[0n');
        else if (n === 6) {
          var ry = this.originMode ? this.y - this.top : this.y;
          this.emit('data', '\x1b[' + (ry + 1) + ';' + (this.x + 1) + 'R');
        }
        break;
      case 'c':
        if (n === 0) this.emit('data', '\x1b[?62;c');
        break;
      case 'r':
        var t = (l[0] || 1) - 1;
        var b = (l[1] || this.rows) - 1;
        if (t < b && b < this.rows) {
          this.top = t;
          this.bottom = b;
          this.moveTo(0, 0);
        }
        break;
      case 's':
        this.saveCursor();
        break;
      case 'u':
        this.restoreCursor();
        break;
      case 't':
        break;
    }
  };

  Emulator.prototype.eraseDisplay = function (n) {
    if (n === 0) {
      this.eraseRange(this.y, this.x, this.cols);
      for (var r = this.y + 1; r < this.rows; r++) this.eraseRange(r, 0, this.cols);
    } else if (n === 1) {
      for (var r2 = 0; r2 < this.y; r2++) this.eraseRange(r2, 0, this.cols);
      this.eraseRange(this.y, 0, this.x + 1);
    } else if (n === 2) {
      for (var r3 = 0; r3 < this.rows; r3++) this.eraseRange(r3, 0, this.cols);
    } else if (n === 3) {
      this.scrollback = [];
    }
  };

  Emulator.prototype.privateMode = function (mode, on) {
    switch (mode) {
      case 1:
        this.appCursorKeys = on;
        break;
      case 6:
        this.originMode = on;
        this.moveTo(0, 0);
        break;
      case 7:
        this.autowrap = on;
        break;
      case 25:
        this.cursorVisible = on;
        break;
      case 47:
      case 1047:
      case 1049:
        this.setAlt(on, mode === 1049);
        break;
      case 2004:
        this.bracketedPaste = on;
        break;
    }
  };

  Emulator.prototype.setAlt = function (on, saveCursor) {
    if (on === this.inAlt) return;
    if (on) {
      if (saveCursor) this.saveCursor();
      this.altScreen = this.screen;
      this.screen = this.makeScreen();
      this.inAlt = true;
    } else {
      this.screen = this.altScreen || this.makeScreen();
      this.altScreen = null;
      this.inAlt = false;
      if (saveCursor) this.restoreCursor();
    }
    this.top = 0;
    this.bottom = this.rows - 1;
    this.dirty = true;
  };

  Emulator.prototype.sgr = function (l) {
    if (l.length === 0) l = [0];
    for (var i = 0; i < l.length; i++) {
      var v = l[i];
      if (v === 0) {
        this.fg = DEFAULT;
        this.bg = DEFAULT;
        this.attr = 0;
      } else if (v === 1) this.attr |= A_BOLD;
      else if (v === 2) this.attr |= A_DIM;
      else if (v === 3) this.attr |= A_ITALIC;
      else if (v === 4) this.attr |= A_UNDERLINE;
      else if (v === 5 || v === 6) this.attr |= A_BLINK;
      else if (v === 7) this.attr |= A_INVERSE;
      else if (v === 8) this.attr |= A_HIDDEN;
      else if (v === 9) this.attr |= A_STRIKE;
      else if (v === 22) this.attr &= ~(A_BOLD | A_DIM);
      else if (v === 23) this.attr &= ~A_ITALIC;
      else if (v === 24) this.attr &= ~A_UNDERLINE;
      else if (v === 25) this.attr &= ~A_BLINK;
      else if (v === 27) this.attr &= ~A_INVERSE;
      else if (v === 28) this.attr &= ~A_HIDDEN;
      else if (v === 29) this.attr &= ~A_STRIKE;
      else if (v >= 30 && v <= 37) this.fg = v - 30;
      else if (v === 39) this.fg = DEFAULT;
      else if (v >= 40 && v <= 47) this.bg = v - 40;
      else if (v === 49) this.bg = DEFAULT;
      else if (v >= 90 && v <= 97) this.fg = v - 90 + 8;
      else if (v >= 100 && v <= 107) this.bg = v - 100 + 8;
      else if (v === 38 || v === 48) {
        var target = v === 38 ? 'fg' : 'bg';
        if (l[i + 1] === 5 && i + 2 < l.length) {
          this[target] = Math.max(0, Math.min(255, l[i + 2]));
          i += 2;
        } else if (l[i + 1] === 2 && i + 4 < l.length) {
          this[target] = RGB_FLAG | ((l[i + 2] & 255) << 16) | ((l[i + 3] & 255) << 8) | (l[i + 4] & 255);
          i += 4;
        } else {
          break;
        }
      }
    }
  };

  Emulator.prototype.line = function (index, offset) {
    var total = this.scrollback.length + this.rows;
    var start = total - this.rows - offset;
    var i = start + index;
    if (i < 0) return null;
    if (i < this.scrollback.length) {
      var row = this.scrollback[i];
      if (row.length !== this.cols) {
        row = row.slice(0, this.cols);
        while (row.length < this.cols) row.push(blankCell());
      }
      return row;
    }
    return this.screen[i - this.scrollback.length];
  };

  Emulator.prototype.encodeKey = function (name, mods) {
    var m = 1 + (mods.shift ? 1 : 0) + (mods.alt ? 2 : 0) + (mods.ctrl ? 4 : 0);
    var app = this.appCursorKeys && m === 1;
    var cursor = { ArrowUp: 'A', ArrowDown: 'B', ArrowRight: 'C', ArrowLeft: 'D', Home: 'H', End: 'F' };
    if (cursor[name]) {
      if (m > 1) return '\x1b[1;' + m + cursor[name];
      return (app ? '\x1bO' : '\x1b[') + cursor[name];
    }
    var tilde = { Insert: 2, Delete: 3, PageUp: 5, PageDown: 6 };
    if (tilde[name]) return '\x1b[' + tilde[name] + (m > 1 ? ';' + m : '') + '~';
    var fkeys = { F1: 'P', F2: 'Q', F3: 'R', F4: 'S' };
    if (fkeys[name]) return m > 1 ? '\x1b[1;' + m + fkeys[name] : '\x1bO' + fkeys[name];
    var ftilde = { F5: 15, F6: 17, F7: 18, F8: 19, F9: 20, F10: 21, F11: 23, F12: 24 };
    if (ftilde[name]) return '\x1b[' + ftilde[name] + (m > 1 ? ';' + m : '') + '~';
    switch (name) {
      case 'Enter':
        return '\r';
      case 'Backspace':
        return mods.ctrl ? '\x08' : mods.alt ? '\x1b\x7f' : '\x7f';
      case 'Tab':
        return mods.shift ? '\x1b[Z' : '\t';
      case 'Escape':
        return '\x1b';
    }
    return null;
  };

  Emulator.prototype.ctrlChar = function (ch) {
    var c = ch.charCodeAt(0);
    if (c >= 97 && c <= 122) return String.fromCharCode(c - 96);
    if (c >= 64 && c <= 95) return String.fromCharCode(c - 64);
    if (ch === ' ') return '\x00';
    if (ch === '?') return '\x7f';
    return null;
  };

  var api = { Emulator: Emulator, DEFAULT: DEFAULT, RGB_FLAG: RGB_FLAG, A_BOLD: A_BOLD, A_DIM: A_DIM, A_ITALIC: A_ITALIC, A_UNDERLINE: A_UNDERLINE, A_BLINK: A_BLINK, A_INVERSE: A_INVERSE, A_HIDDEN: A_HIDDEN, A_STRIKE: A_STRIKE };
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  else root.TerminalEmulator = api;
})(typeof window !== 'undefined' ? window : this);
