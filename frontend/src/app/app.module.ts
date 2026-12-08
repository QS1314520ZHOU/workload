import { BrowserModule } from '@angular/platform-browser';
import { NgModule } from '@angular/core';
import { HttpClientModule } from '@angular/common/http';
import { FormsModule } from '@angular/forms';

import { AppRoutingModule } from './app-routing.module';
import { AppComponent } from './app.component';
import { PatientCardComponent } from './patient-card/patient-card.component';
import { WorkloadComponent } from './workload/workload.component';
import { MedicalGroupAdminComponent } from './workload/medical-group-admin.component';

@NgModule({
  declarations: [
    AppComponent,
    PatientCardComponent,
    WorkloadComponent,
    MedicalGroupAdminComponent
  ],
  imports: [
    BrowserModule,
    AppRoutingModule,
    HttpClientModule,
    FormsModule
  ],
  providers: [],
  bootstrap: [AppComponent]
})
export class AppModule { }
