import { HttpClient, HttpErrorResponse, HttpParams } from '@angular/common/http';
import { Injectable, inject, signal } from '@angular/core';
import { firstValueFrom, Observable } from 'rxjs';
import {
  ClusterInfo,
  CollectionDetails,
  CollectionSummary,
  CompactionReport,
  CreateCollectionRequest,
  Doc,
  DocumentResponse,
  FindRequest,
  FindResponse,
  ImportReport,
  IndexInfo,
  NodeInfo,
  PartitionInfo,
  QueryStats,
} from './models';

const BASE_URL_KEY = 'docdb.baseUrl';

/**
 * Le seul point d'accès à l'API REST de DocDB.
 *
 * `baseUrl` désigne le nœud interrogé : vide = celui qui sert l'interface. Quand la base sera répliquée
 * (étape 5), la page Cluster permettra de viser un autre nœud (lire sur un follower, par exemple).
 */
@Injectable({ providedIn: 'root' })
export class ApiService {
  private readonly http = inject(HttpClient);

  readonly baseUrl = signal<string>(readStoredBaseUrl());

  useNode(url: string): void {
    const value = url.replace(/\/+$/, '');
    this.baseUrl.set(value);
    try {
      if (value) {
        localStorage.setItem(BASE_URL_KEY, value);
      } else {
        localStorage.removeItem(BASE_URL_KEY);
      }
    } catch {
      // stockage indisponible (navigation privée) : le choix vaut pour cette session
    }
  }

  // ---------------------------------------------------------------- nœud et cluster

  node(): Promise<NodeInfo> {
    return this.call(this.http.get<NodeInfo>(this.url('/node')));
  }

  cluster(): Promise<ClusterInfo> {
    return this.call(this.http.get<ClusterInfo>(this.url('/cluster')));
  }

  health(): Promise<{ status: string }> {
    return this.call(this.http.get<{ status: string }>(this.url('/actuator/health')));
  }

  // ---------------------------------------------------------------- collections

  collections(): Promise<CollectionSummary[]> {
    return this.call(this.http.get<CollectionSummary[]>(this.url('/collections')));
  }

  collection(name: string): Promise<CollectionDetails> {
    return this.call(this.http.get<CollectionDetails>(this.url(`/collections/${enc(name)}`)));
  }

  createCollection(request: CreateCollectionRequest): Promise<CollectionSummary> {
    return this.call(this.http.post<CollectionSummary>(this.url('/collections'), request));
  }

  dropCollection(name: string): Promise<unknown> {
    return this.call(this.http.delete(this.url(`/collections/${enc(name)}`)));
  }

  compact(name: string): Promise<CompactionReport> {
    return this.call(this.http.post<CompactionReport>(this.url(`/collections/${enc(name)}/compact`), {}));
  }

  partitions(name: string): Promise<PartitionInfo[]> {
    return this.call(this.http.get<PartitionInfo[]>(this.url(`/collections/${enc(name)}/partitions`)));
  }

  importFile(name: string, file: File): Promise<ImportReport> {
    const form = new FormData();
    form.append('file', file, file.name);
    return this.call(this.http.post<ImportReport>(this.url(`/collections/${enc(name)}/import`), form));
  }

  // ---------------------------------------------------------------- documents

  listDocs(name: string, limit: number, skip: number): Promise<FindResponse> {
    const params = new HttpParams().set('limit', limit).set('skip', skip);
    return this.call(this.http.get<FindResponse>(this.url(`/collections/${enc(name)}/docs`), { params }));
  }

  /** Lecture par _id, avec les statistiques (index _id, partitions lues…). */
  getDoc(name: string, id: string): Promise<DocumentResponse> {
    const params = new HttpParams().set('explain', true);
    return this.call(this.http.get<DocumentResponse>(this.url(`/collections/${enc(name)}/docs/${enc(id)}`), { params }));
  }

  insert(name: string, doc: unknown): Promise<{ _id?: string; ids?: string[]; count?: number }> {
    return this.call(this.http.post<{ _id?: string; ids?: string[]; count?: number }>(this.url(`/collections/${enc(name)}/docs`), doc));
  }

  replace(name: string, id: string, doc: unknown): Promise<unknown> {
    return this.call(this.http.put(this.url(`/collections/${enc(name)}/docs/${enc(id)}`), doc));
  }

  update(name: string, id: string, patch: unknown): Promise<unknown> {
    return this.call(this.http.patch(this.url(`/collections/${enc(name)}/docs/${enc(id)}`), patch));
  }

  remove(name: string, id: string): Promise<unknown> {
    return this.call(this.http.delete(this.url(`/collections/${enc(name)}/docs/${enc(id)}`)));
  }

  find(name: string, request: FindRequest): Promise<FindResponse> {
    return this.call(this.http.post<FindResponse>(this.url(`/collections/${enc(name)}/find`), request));
  }

  explain(name: string, request: FindRequest): Promise<{ stats: QueryStats }> {
    const params = new HttpParams().set('explain', true);
    return this.call(this.http.post<{ stats: QueryStats }>(this.url(`/collections/${enc(name)}/find`), request, { params }));
  }

  // ---------------------------------------------------------------- index

  indexes(name: string): Promise<IndexInfo[]> {
    return this.call(this.http.get<IndexInfo[]>(this.url(`/collections/${enc(name)}/indexes`)));
  }

  createIndex(name: string, field: string, unique: boolean): Promise<{ field: string; created: boolean }> {
    return this.call(this.http.post<{ field: string; created: boolean }>(this.url(`/collections/${enc(name)}/indexes`), { field, unique }));
  }

  dropIndex(name: string, field: string): Promise<unknown> {
    return this.call(this.http.delete(this.url(`/collections/${enc(name)}/indexes/${enc(field)}`)));
  }

  reindex(name: string): Promise<IndexInfo[]> {
    return this.call(this.http.post<IndexInfo[]>(this.url(`/collections/${enc(name)}/reindex`), {}));
  }

  // ---------------------------------------------------------------- interne

  private url(path: string): string {
    return this.baseUrl() + path;
  }

  private call<T>(request: Observable<T>): Promise<T> {
    return firstValueFrom(request);
  }
}

/** Le message à montrer pour une erreur de l'API (le corps JSON {status, error, message} du serveur). */
export function errorMessage(error: unknown): string {
  if (error instanceof HttpErrorResponse) {
    if (error.status === 0) {
      return 'Serveur injoignable : « docdb serve » est-il lancé ?';
    }
    const body = error.error as { message?: string } | string | null;
    if (body && typeof body === 'object' && body.message) {
      return `${error.status} · ${body.message}`;
    }
    return `${error.status} · ${error.statusText || 'erreur'}`;
  }
  return error instanceof Error ? error.message : String(error);
}

function enc(value: string): string {
  return encodeURIComponent(value);
}

function readStoredBaseUrl(): string {
  try {
    return localStorage.getItem(BASE_URL_KEY) ?? '';
  } catch {
    return '';
  }
}
