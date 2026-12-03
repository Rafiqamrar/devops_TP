import { Pipe, PipeTransform } from '@angular/core';

/** 63326713 → « 60,4 Mo ». */
@Pipe({ name: 'bytes' })
export class BytesPipe implements PipeTransform {
  transform(value: number | null | undefined): string {
    if (value == null) {
      return '—';
    }
    const units = ['o', 'Ko', 'Mo', 'Go'];
    let n = value;
    let unit = 0;
    while (n >= 1024 && unit < units.length - 1) {
      n /= 1024;
      unit++;
    }
    return unit === 0 ? `${n} o` : `${n.toLocaleString('fr-FR', { maximumFractionDigits: 1 })} ${units[unit]}`;
  }
}

/** 59000 → « 59 000 ». */
@Pipe({ name: 'num' })
export class NumPipe implements PipeTransform {
  transform(value: number | null | undefined): string {
    return value == null ? '—' : value.toLocaleString('fr-FR');
  }
}

/** Des microsecondes (QueryStats.micros) en durée lisible : « 0,35 ms », « 245 ms », « 1,39 s ». */
@Pipe({ name: 'micros' })
export class MicrosPipe implements PipeTransform {
  transform(value: number | null | undefined): string {
    if (value == null) {
      return '—';
    }
    const ms = value / 1000;
    if (ms < 10) {
      return `${ms.toLocaleString('fr-FR', { maximumFractionDigits: 2 })} ms`;
    }
    if (ms < 1000) {
      return `${Math.round(ms).toLocaleString('fr-FR')} ms`;
    }
    return `${(ms / 1000).toLocaleString('fr-FR', { maximumFractionDigits: 2 })} s`;
  }
}

/** Une durée en millisecondes : « 3 h 12 min ». */
@Pipe({ name: 'uptime' })
export class UptimePipe implements PipeTransform {
  transform(ms: number | null | undefined): string {
    if (ms == null) {
      return '—';
    }
    const s = Math.floor(ms / 1000);
    const d = Math.floor(s / 86400);
    const h = Math.floor((s % 86400) / 3600);
    const m = Math.floor((s % 3600) / 60);
    if (d > 0) {
      return `${d} j ${h} h`;
    }
    if (h > 0) {
      return `${h} h ${m} min`;
    }
    return m > 0 ? `${m} min ${s % 60} s` : `${s} s`;
  }
}

/** Un objet en JSON indenté. */
@Pipe({ name: 'pretty' })
export class PrettyJsonPipe implements PipeTransform {
  transform(value: unknown): string {
    return JSON.stringify(value, null, 2);
  }
}
