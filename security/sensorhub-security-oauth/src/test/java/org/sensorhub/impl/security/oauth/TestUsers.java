/***************************** BEGIN LICENSE BLOCK ***************************

The contents of this file are subject to the Mozilla Public License, v. 2.0.
If a copy of the MPL was not distributed with this file, You can obtain one
at http://mozilla.org/MPL/2.0/.

Software distributed under the License is distributed on an "AS IS" basis,
WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
for the specific language governing rights and limitations under the License.

Copyright (C) 2026 GeoRobotix Innovative Research. All Rights Reserved.

******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.security.oauth;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.sensorhub.api.security.IPermissionPath;
import org.sensorhub.api.security.ISecurityManager;
import org.sensorhub.api.security.IUserInfo;
import org.sensorhub.api.security.IUserRegistry;


/**
 * The user registry of a test node, and a security manager that gives it
 */
class TestUsers extends ConcurrentHashMap<String, IUserInfo> implements IUserRegistry
{
    private static final long serialVersionUID = 1L;

    // false: the node has no user registry and does not check permissions
    boolean accessControl = true;

    // true: the node stops, and the user registry stopped first
    boolean stopped;


    ISecurityManager securityManager()
    {
        return (ISecurityManager)Proxy.newProxyInstance(
            ISecurityManager.class.getClassLoader(), new Class<?>[] {ISecurityManager.class},
            (proxy, method, args) -> {
                switch (method.getName())
                {
                    case "isAccessControlEnabled":
                        return accessControl;
                    case "getUserRegistry":
                        if (stopped || !accessControl)
                            throw new IllegalStateException("No IUserRegistry implementation registered");
                        return this;
                    case "getUserInfo":
                        return get(args[0]);
                    default:
                        throw new UnsupportedOperationException(method.getName());
                }
            });
    }


    /* a user that the operator added to the node */
    static IUserInfo localUser(String userID, String password, String... roles)
    {
        return new IUserInfo() {
            public String getId() { return userID; }
            public String getName() { return userID; }
            public String getDescription() { return null; }
            public String getPassword() { return password; }
            public Collection<String> getRoles() { return List.of(roles); }
            public Map<String, Object> getAttributes() { return Map.of(); }
            public Collection<IPermissionPath> getAllowList() { return List.of(); }
            public Collection<IPermissionPath> getDenyList() { return List.of(); }
        };
    }


    @Override
    public void addAllowPermissions(String id, Collection<IPermissionPath> permissions)
    {
    }


    @Override
    public void addDenyPermissions(String id, Collection<IPermissionPath> permissions)
    {
    }


    @Override
    public void removeAllowPermissions(String id, Collection<IPermissionPath> permissions)
    {
    }


    @Override
    public void removeDenyPermissions(String id, Collection<IPermissionPath> permissions)
    {
    }
}
