import { Routes } from '@angular/router';

export const routes: Routes = [
  { path: '', loadComponent: () => import('./pages/dashboard').then((m) => m.Dashboard), title: 'DocDB · Tableau de bord' },
  { path: 'collections', loadComponent: () => import('./pages/collections').then((m) => m.Collections), title: 'DocDB · Collections' },
  {
    path: 'collections/:name',
    loadComponent: () => import('./pages/collection-detail').then((m) => m.CollectionDetail),
    title: 'DocDB · Collection',
  },
  { path: 'cluster', loadComponent: () => import('./pages/cluster').then((m) => m.Cluster), title: 'DocDB · Cluster' },
  { path: 'api', loadComponent: () => import('./pages/api-reference').then((m) => m.ApiReference), title: 'DocDB · API' },
  { path: '**', redirectTo: '' },
];
