/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.

Copyright (C) 2018 Delta Air Lines, Inc. All Rights Reserved.

******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.sensor.navDb;

import org.sensorhub.api.config.DisplayInfo;
import org.sensorhub.api.sensor.SensorConfig;


public class NavConfig extends SensorConfig
{   
    
    @DisplayInfo(desc="Path of CSV file containing a subset of airports to expose data for")
    public String airportFilterPath;


    @DisplayInfo(desc="Period at which to check if the navigation database was reloaded "
        + "(e.g. new AIRAC cycle) and publish its entries again, in seconds (0 to disable)")
    public int reloadCheckPeriod = 300;

    
}
