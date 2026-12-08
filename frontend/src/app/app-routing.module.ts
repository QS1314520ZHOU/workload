import { NgModule } from '@angular/core';
import { RouterModule, Routes } from '@angular/router';

import { PatientCardComponent } from './patient-card/patient-card.component';
import { WorkloadComponent } from './workload/workload.component';

const routes: Routes = [
  { path: 'workload', component: WorkloadComponent },
  { path: '**', component: PatientCardComponent }
];

@NgModule({
  imports: [RouterModule.forRoot(routes)],
  exports: [RouterModule]
})
export class AppRoutingModule { }
