/** Les objets JSON de l'API REST de DocDB (miroir de fr.enseirb.docdb.api.ApiModels). */

export type Doc = Record<string, unknown> & { _id: string; _v?: number };

export interface QueryStats {
  plan: 'COLLSCAN' | 'IXSCAN' | 'MIXED' | string;
  index: string | null;
  returned: number;
  keysExamined: number;
  docsExamined: number;
  bytesRead: number;
  indexBytesRead: number;
  filesOpened: number;
  micros: number;
  considered: string[];
  partitions: string[];
  partitionsTotal: number;
}

export interface FindRequest {
  filter?: unknown;
  limit?: number;
  skip?: number;
  hint?: string | null;
  collscan?: boolean;
}

export interface FindResponse {
  docs: Doc[];
  stats: QueryStats;
  skip: number;
  limit: number;
  hasMore: boolean;
}

export interface DocumentResponse {
  doc: Doc | null;
  stats: QueryStats;
}

export interface Partitioning {
  strategy: 'hash' | 'range' | 'value';
  key: string;
  partitions?: number;
  bounds?: (string | number)[];
}

export interface CollectionSummary {
  name: string;
  partitioned: boolean;
  strategy: string | null;
  partitioning: Partitioning | null;
}

export interface CollectionStats {
  liveDocs: number;
  totalLines: number;
  deadLines: number;
  corruptLines: number;
  fileSizeBytes: number;
}

export interface IndexInfo {
  field: string;
  unique: boolean;
  multikey: boolean;
  fileEntries: number;
  logEntries: number;
  fileBytes: number;
}

export interface PartitionInfo {
  partition: string;
  liveDocs: number;
  fileSizeBytes: number;
}

export interface CollectionDetails extends CollectionSummary {
  stats: CollectionStats;
  indexes: IndexInfo[];
  partitions: PartitionInfo[];
}

export interface CreateCollectionRequest {
  name: string;
  partitioning?: Partitioning;
}

export interface CompactionReport {
  linesBefore: number;
  linesAfter: number;
  bytesBefore: number;
  bytesAfter: number;
  micros: number;
}

export interface ImportReport {
  file: string;
  rows: number;
  micros: number;
  dataBytes: number;
  indexBytes: number;
}

/** GET /node : ce nœud. `features` dit quels écrans ont un sens (réplication, sharding : étapes suivantes). */
export interface NodeInfo {
  nodeId: string;
  version: string;
  dataDir: string;
  fsync: string;
  startedAt: number;
  uptimeMs: number;
  role: 'standalone' | 'leader' | 'follower' | string;
  features: string[];
}

export interface NodeStatus {
  id: string;
  url: string;
  role: string;
  status: 'UP' | 'DOWN' | 'CATCHING_UP' | string;
  self: boolean;
  lastLsn: number | null;
}

/** GET /cluster : `standalone` aujourd'hui, `replicated` après l'étape 5. */
export interface ClusterInfo {
  mode: 'standalone' | 'replicated' | 'sharded' | string;
  leader: string | null;
  writeConcern: string | null;
  nodes: NodeStatus[];
}

export interface ApiError {
  status: number;
  error: string;
  message: string;
}
