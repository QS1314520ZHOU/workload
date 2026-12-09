import { NgModule } from '@angular/core';
import { RouterModule, Routes } from '@angular/router';

import { WorkloadComponent } from './workload/workload.component';

const routes: Routes = [
  { path: '', component: WorkloadComponent },
  { path: 'workload', component: WorkloadComponent },
  { path: '**', component: WorkloadComponent }
];

@NgModule({
  imports: [RouterModule.forRoot(routes)],
  exports: [RouterModule]
})
export class AppRoutingModule { }
