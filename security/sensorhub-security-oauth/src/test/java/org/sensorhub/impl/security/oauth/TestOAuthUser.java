/***************************** BEGIN LICENSE BLOCK ***************************

 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 ******************************* END LICENSE BLOCK ***************************/

package org.sensorhub.impl.security.oauth;

import static org.junit.Assert.*;
import java.util.List;
import org.eclipse.jetty.util.security.Credential;
import org.junit.Test;


public class TestOAuthUser
{

    @Test
    public void testPasswordIsNotEmpty()
    {
        var user = new OAuthUser("alice", List.of("anon"));
        assertNotNull(user.getPassword());
        assertTrue(user.getPassword().length() >= 32);
    }


    @Test
    public void testEmptyPasswordDoesNotMatch()
    {
        var user = new OAuthUser("alice", List.of("anon"));
        var stored = Credential.getCredential(user.getPassword());
        assertFalse(stored.check(""));
        assertFalse(stored.check(new char[0]));
        assertFalse(stored.check("alice"));
    }


    @Test
    public void testPasswordIsDifferentForEachUser()
    {
        var user1 = new OAuthUser("alice", List.of("anon"));
        var user2 = new OAuthUser("alice", List.of("anon"));
        assertNotEquals(user1.getPassword(), user2.getPassword());
        assertEquals(user1.getPassword(), user1.getPassword());
    }
}
